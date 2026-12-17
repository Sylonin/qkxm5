package red.piper.wfanc.bluetooth

private const val OPCODE_GET_SUPPORT_FUNCTION: Byte = 0x06
private const val SUPPORT_FUNCTION_FIXED_VALUE: Byte = 0x00
private const val OPCODE_ANC_SET: Byte = 0x68
private const val OPCODE_ANC_STATUS_GET: Byte = 0x66
private const val NC_ASM_VALUE_CHANGED: Byte = 0x01
private const val OPCODE_GET_BATTERY_STATUS: Byte = 0x22
private const val OPCODE_ASSIGNABLE_SETTINGS_GET: Byte = 0xf6.toByte()
private const val OPCODE_ASSIGNABLE_SETTINGS_SET: Byte = 0xf8.toByte()
private const val OPCODE_TOUCH_CAPABILITY_GET: Byte = 0xf0.toByte()
private const val OPCODE_TOUCH_EXT_GET: Byte = 0xfa.toByte()
private const val OPCODE_TOUCH_EXT_SET: Byte = 0xfc.toByte()
private const val OPCODE_ALERT_SET_STATUS: Byte = 0x94.toByte()
private const val OPCODE_ALERT_SET_PARAM: Byte = 0x98.toByte()
private const val ALERT_TYPE_FIXED_MESSAGE: Byte = 0x00
private const val OPCODE_WEARING_STATUS_GET: Byte = 0xf2.toByte()
private const val WEARING_STATUS_CHECKER: Byte = 0x00
private const val OPCODE_LOG_SET_STATUS: Byte = 0xc4.toByte()
private const val LOG_TYPE_TIME_SERIES_OPERATION_LOG: Byte = 0x01
private const val ENABLE: Byte = 0x00

/**
 * The "table1 system" param id holding touch-sensor presets for *both* earbuds at once: a single
 * combined record, content `[0x02, leftPresetByte, rightPresetByte]` -- not one param per side.
 * Confirmed live: with left already on `PLAYBACK_CONTROL`, changing only the third content byte
 * (leaving the rest untouched) flipped the *right* earbud's tap behavior from Play/Pause to Ambient
 * Sound Control, independent of the left earbud. (An earlier hypothesis -- that this was a per-side
 * param with the third byte a fixed side-selector, and that the right side lived under a separate,
 * unlocated param id -- was live-tested and disproven: an exhaustive sweep of every responsive
 * param id in both `MessageType.COMMAND1`'s `0x00..0x70` and `COMMAND2`'s `0x00..0x10` found no
 * second matching record.)
 */
internal const val ASSIGNABLE_SETTINGS_PARAM_ID: Byte = 0x03

/** The "table1 system" param id of the voice assistant setting (libmdr `SystemInquiredType`). */
internal const val VOICE_ASSISTANT_PARAM_ID: Byte = 0x04

/**
 * A command the phone can send to the earbuds over the Sony V2 protocol. Opcodes and wire layouts
 * are taken from https://github.com/usering-around/sony-wf1000xm5-controller
 * (sony-wf1000xm5/src/command.rs), which reverse-engineered them from Sony's own app.
 */
sealed interface Command {
  val messageType: MessageType

  fun payload(): ByteArray

  /**
   * Handshake sent immediately after opening the socket; must be ack'd before anything else.
   * Answered by [Payload.InitReply].
   */
  data object Init : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(0, 0)
  }

  /** Acknowledges a frame the earbuds sent us, identified by its sequence number. */
  data class Ack(val respondingToSeq: Int) : Command {
    override val messageType = MessageType.ACK

    override fun payload() = ByteArray(0)
  }

  /**
   * Asks which table1 functions the model supports; answered by [Payload.SupportedFunctions]. Sound
   * Connect 13.4.0 builds it as `[CONNECT_GET_SUPPORT_FUNCTION (0x06),
   * ConnectInquiredType.FIXED_VALUE (0x00)]` (`v2.table1.Command`, `tm0.l`).
   */
  data object GetSupportFunctions : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_GET_SUPPORT_FUNCTION, SUPPORT_FUNCTION_FIXED_VALUE)
  }

  /**
   * Writes a whole NC/ASM record of [type]. [NcAsmType.DUAL] layout from
   * usering-around/sony-wf1000xm5-controller (`command.rs`), confirmed by Sound Connect 13.4.0's
   * `fn0.f`; [NcAsmType.DUAL_NOISE_ADAPTATION] appends noise adaptation on/off and its sensitivity,
   * per Sound Connect's `dn0.d1` builder and `fn0.g.g`. The mode byte is `0x00` while off, matching
   * what the earbuds report.
   */
  data class SetAnc(val type: NcAsmType, val settings: NcAsmSettings) : Command {
    init {
      require(settings.ambientLevel in 0..20) {
        "ambientLevel must be within 0..20, was ${settings.ambientLevel}"
      }
    }

    override val messageType = MessageType.COMMAND1

    override fun payload(): ByteArray {
      val dual =
          byteArrayOf(
              OPCODE_ANC_SET,
              type.byteValue,
              // ValueChangeStatus.CHANGED; UNDER_CHANGING (0x00) is for a slider still being
              // dragged
              NC_ASM_VALUE_CHANGED,
              if (settings.mode == AncMode.OFF) 0 else 1,
              if (settings.mode == AncMode.AMBIENT_SOUND) 1 else 0,
              if (settings.focusOnVoice) 1 else 0,
              settings.ambientLevel.toByte(),
          )
      return when (type) {
        NcAsmType.DUAL -> dual
        NcAsmType.DUAL_NOISE_ADAPTATION ->
            dual +
                byteArrayOf(
                    if (settings.noiseAdaptive) 1 else 0,
                    settings.noiseAdaptiveSensitivity.byteValue,
                )
      }
    }
  }

  data class GetAncStatus(val type: NcAsmType) : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_ANC_STATUS_GET, type.byteValue)
  }

  data class GetBatteryStatus(val batteryType: BatteryType) : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_GET_BATTERY_STATUS, batteryType.byte)
  }

  /** Reads back the touch-sensor presets currently bound to both earbuds (one combined record). */
  data object GetAssignablePresets : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() =
        byteArrayOf(OPCODE_ASSIGNABLE_SETTINGS_GET, ASSIGNABLE_SETTINGS_PARAM_ID)
  }

  /**
   * Turns on the earbuds' time-series operation log: the `0xc9` `keyXTap`/`opPlay` stream that
   * carries [TapGesture] events. The earbuds send none until a client asks, so this must follow
   * [Init] on every connection. Decompiled from Sound Connect 13.2.1:
   * `table1.Command.LOG_SET_STATUS` is `0xc4`, and `nf0.g$b` builds `[0xc4,
   * LogInquiredType.TIME_SERIES_OPERATIONLOG_NOTIFIER (0x01), EnableDisable.ENABLE (0x00)]`. Type
   * `0x00` (`ACTION_LOG_NOTIFIER`) only uploads JSON usage statistics.
   */
  data object EnableTapTelemetry : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() =
        byteArrayOf(OPCODE_LOG_SET_STATUS, LOG_TYPE_TIME_SERIES_OPERATION_LOG, ENABLE)
  }

  /**
   * Binds [left]/[right] to every touch-sensor gesture on that earbud at once, in one combined
   * write -- both must be sent together since they share a single record; the leading `0x02` flag
   * byte is a constant field observed in every live capture of this record, not currently
   * understood beyond "the app always sends this exact shape".
   */
  data class SetAssignablePresets(val left: AssignablePreset, val right: AssignablePreset) :
      Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() =
        byteArrayOf(
            OPCODE_ASSIGNABLE_SETTINGS_SET,
            ASSIGNABLE_SETTINGS_PARAM_ID,
            0x02,
            left.byteValue,
            right.byteValue,
        )
  }

  /**
   * Asks what each touch sensor can be bound to; answered by [Payload.TouchCapabilityStatus].
   * `[0xf0, 0x03]` is libmdr's `SystemGetCapability` with type ASSIGNABLE_SETTINGS (0x03); Sound
   * Connect sends it only when support function 0xF3 is listed.
   */
  data object GetTouchCapability : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_TOUCH_CAPABILITY_GET, ASSIGNABLE_SETTINGS_PARAM_ID)
  }

  /**
   * Reads the per-gesture functions of every preset; answered by [Payload.TouchExtStatus]. `[0xfa,
   * 0x03]` is libmdr's `SystemGetExtParam` with type ASSIGNABLE_SETTINGS.
   */
  data object GetTouchExtSettings : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_TOUCH_EXT_GET, ASSIGNABLE_SETTINGS_PARAM_ID)
  }

  /**
   * Replaces the per-gesture functions of every preset listed in [settings]. Layout `[0xfc, 0x03,
   * nPresets, (preset, nPairs, (action, function) x nPairs) x nPresets]`, libmdr's
   * `SystemSetExtParamAssignableSettings`. Confirmed on a WF-1000XM6, which echoes the stored list
   * as `0xfd 0x03`. Send the full list read with [GetTouchExtSettings] and change only what is
   * needed.
   */
  data class SetTouchExtSettings(val settings: TouchExtSettings) : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload(): ByteArray {
      val out = ArrayList<Byte>()
      out.add(OPCODE_TOUCH_EXT_SET)
      out.add(ASSIGNABLE_SETTINGS_PARAM_ID)
      out.add(settings.presets.size.toByte())
      for (preset in settings.presets) {
        out.add(preset.preset.byteValue)
        out.add(preset.actions.size.toByte())
        for (entry in preset.actions) {
          out.add(entry.action.byteValue)
          out.add(entry.function.byteValue)
        }
      }
      return out.toByteArray()
    }
  }

  /** Reads the voice assistant setting; answered by [Payload.VoiceAssistantStatus]. */
  data object GetVoiceAssistant : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_ASSIGNABLE_SETTINGS_GET, VOICE_ASSISTANT_PARAM_ID)
  }

  /**
   * Writes the voice assistant setting. `[0xf8, 0x04, value]`; confirmed on a WF-1000XM6, where
   * `0x30` turned the assistant back on after it was switched off (`0xff`).
   */
  data class SetVoiceAssistant(val value: VoiceAssistant) : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() =
        byteArrayOf(OPCODE_ASSIGNABLE_SETTINGS_SET, VOICE_ASSISTANT_PARAM_ID, value.byteValue)
  }

  /**
   * Turns on the earbuds' fixed-message alerts, which they send as [Payload.AlertNotified]. Without
   * it the WF-1000XM6 silently refuses a preset pair it would otherwise ask about. `[0x94, 0x00,
   * ENABLE]`, libmdr's `AlertSetStatusFixedMessage`; Sound Connect sends it after connecting when
   * support function 0x90 is listed.
   */
  data object EnableAlerts : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() = byteArrayOf(OPCODE_ALERT_SET_STATUS, ALERT_TYPE_FIXED_MESSAGE, ENABLE)
  }

  /**
   * Answers a [Payload.AlertNotified] that asks a question. [alert] is the alert's message type.
   * `[0x98, 0x00, alert, action]` with action 0x01 POSITIVE or 0x00 NEGATIVE, libmdr's
   * `AlertSetParamFixedMessage`.
   */
  data class AnswerAlert(val alert: Int, val positive: Boolean) : Command {
    override val messageType = MessageType.COMMAND1

    override fun payload() =
        byteArrayOf(
            OPCODE_ALERT_SET_PARAM,
            ALERT_TYPE_FIXED_MESSAGE,
            alert.toByte(),
            if (positive) 0x01 else 0x00,
        )
  }

  /**
   * Asks whether each earbud is worn; answered by [Payload.WearingStatus] on
   * [MessageType.COMMAND2]. `[0xf2, 0x00]` is libmdr's Table 2 `WEARING_STATUS_CHECKER` get; a real
   * WF-1000XM6 answers `[0xf3, 0x00, code]`.
   */
  data object GetWearingStatus : Command {
    override val messageType = MessageType.COMMAND2

    override fun payload() = byteArrayOf(OPCODE_WEARING_STATUS_GET, WEARING_STATUS_CHECKER)
  }
}

/**
 * Serializes [command] into a full wire frame. [seqNumber] is the outbound sequence counter used
 * for ordinary commands; acknowledgements instead echo (1 - the sequence number of the frame
 * they're responding to), per the protocol's ack convention.
 */
fun buildCommand(command: Command, seqNumber: Int): ByteArray {
  val seq =
      when (command) {
        is Command.Ack -> (1 - command.respondingToSeq).mod(256)
        else -> seqNumber
      }
  return encodeFrame(command.messageType, seq, command.payload())
}
