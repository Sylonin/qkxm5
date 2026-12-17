package red.piper.wfanc.bluetooth

private const val PAYLOAD_INIT_REPLY = 0x1
private const val PAYLOAD_SUPPORT_FUNCTION_RET = 0x07
private const val SUPPORT_FUNCTION_FIXED_VALUE: Byte = 0x00
private const val PAYLOAD_BATTERY_LEVEL = 0x23
private const val PAYLOAD_BATTERY_LEVEL_NOTIFY = 0x25
private const val PAYLOAD_LEA_NOTIFY = 0x49
private const val LEA_TYPE_CHANGE_CONNECTION_PROFILE: Byte = 0x0e
private const val LEA_TYPE_DISCONNECTING: Byte = 0x0f
private const val PAYLOAD_ANC_AVAILABILITY_NOTIFY = 0x65
private const val PAYLOAD_ANC_STATUS = 0x67
private const val PAYLOAD_ANC_STATUS_NOTIFY = 0x69
private const val PAYLOAD_ALERT_NOTIFY = 0x99
private const val ALERT_TYPE_FIXED_MESSAGE: Byte = 0x00
private const val PAYLOAD_TAP_TELEMETRY = 0xc9
private const val PAYLOAD_TOUCH_CAPABILITY_RET = 0xf1
private const val PAYLOAD_ASSIGNABLE_SETTINGS_RET = 0xf7
private const val PAYLOAD_ASSIGNABLE_SETTINGS_NOTIFY = 0xf9
private const val PAYLOAD_TOUCH_EXT_RET = 0xfb
private const val PAYLOAD_TOUCH_EXT_NOTIFY = 0xfd
private const val PAYLOAD_WEARING_STATUS_RET = 0xf3
private const val PAYLOAD_WEARING_STATUS_NOTIFY = 0xf5
private const val WEARING_STATUS_CHECKER: Byte = 0x00
private const val ENABLE: Byte = 0x00

/** The earbuds' battery level, as one record: the case on its own, or both buds. */
sealed interface EarbudsBattery {
  data class Case(val percent: Int) : EarbudsBattery

  data class Buds(val left: Int, val right: Int) : EarbudsBattery
}

/**
 * A decoded, application-level message from the earbuds, as opposed to the raw [Frame] it arrived
 * in. Only the payload kinds this app acts on are modeled here; anything else parses to `null` and
 * is ignored (see sony-wf1000xm5/src/payload.rs upstream for the full set).
 */
sealed interface Payload {
  /**
   * The reply to [Command.Init]: `[0x01, 0x00, protocolVersion (4 bytes, big endian), table1,
   * table2]`, where each table byte is libmdr's `EnableDisable` (0x00 means supported). Layout from
   * libmdr's `ConnectRetProtocolInfo`; a real WF-1000XM6 sends `01 00 03 00 30 33 00 00` and a
   * WF-1000XM5 `01 00 03 00 30 18 00 00`.
   */
  data class InitReply(val protocolVersion: Int, val table1: Boolean, val table2: Boolean) : Payload

  data class BatteryLevel(val info: EarbudsBattery) : Payload

  /**
   * The table1 function types the model declared, in reply to [Command.GetSupportFunctions]. Wire
   * layout `[0x07, 0x00, count, (functionType, priority) x count]`, exactly `3 + 2 * count` bytes,
   * per Sound Connect 13.4.0's `tm0.l` validator; priorities are dropped since nothing here uses
   * them.
   */
  data class SupportedFunctions(val functionTypes: Set<Byte>) : Payload

  /**
   * One NC/ASM record of [type]. The earbuds answer for any [NcAsmType] they are asked about, even
   * one they don't use, so consumers must ignore records of a type other than the model's own.
   */
  data class AncStatus(val type: NcAsmType, val settings: NcAsmSettings) : Payload

  /**
   * Whether noise control of [type] can be used right now. Layout `[0x65, type, availability]` with
   * availability as libmdr's `EnableDisable` (0x00 means available), from libmdr's
   * `NcAsmNtfyStatus`. It carries no mode: Sound Connect's controller for the WF-1000XM6 stores it
   * as the "enabled" flag of its NC/ASM state (jadx `s20/d.java`, `l(cm0.b)`).
   */
  data class AncAvailability(val type: NcAsmType, val available: Boolean) : Payload

  /**
   * A physical touch-sensor gesture was just detected, per the earbuds' own telemetry (dataType
   * `0xc9`). Fires unconditionally regardless of what -- if anything -- [AssignablePreset] binds to
   * it on that side; confirmed live for all eight [TapGesture] values.
   */
  data class TapTriggered(val gesture: TapGesture) : Payload

  /**
   * An earbud was put in or taken out, per the same `0xc9` telemetry (`"lUnitWear"`,
   * `"rUnitRemove"`, ...). [side] is `null` for the sideless names libmdr matches. Only the record
   * names come from live captures; their exact binary framing is not decoded, see
   * [parseTapTelemetry].
   */
  data class WearEvent(val side: EarbudSide?, val worn: Boolean) : Payload

  /**
   * Which earbuds are worn, in reply to [Command.GetWearingStatus] (`[0xf3, 0x00, code]`) or as a
   * notify (`[0xf5, 0x00, code]`), both on [MessageType.COMMAND2]. Codes from libmdr's
   * `WearingStatusCode`, confirmed on a WF-1000XM6 (`f3 00 00` both worn, `f3 00 02` left out). The
   * XM6 sends no notify when a bud moves.
   */
  data class WearingStatus(val state: WearState) : Payload

  /**
   * The earbuds say they are about to close the control channel (`[0x49, 0x0f]`, libmdr's
   * `NOTIFY_DISCONNECTING_TANDEM`). Sound Connect closes its side and does not reconnect.
   */
  data object ControlChannelClosing : Payload

  /**
   * The earbuds ask the app to use another control transport (`[0x49, 0x0e, connectionType, address
   * x 17]`, libmdr's `CHANGE_TANDEM_CONNECTION_PROFILE_FOR_ANDROID`). [address] is the 17 ASCII
   * characters of the target Bluetooth address, or `null` if the record is shorter.
   */
  data class ControlTransportSwitch(val transport: ControlTransport, val address: String?) : Payload

  /** What each touch sensor can be bound to, in reply to [Command.GetTouchCapability]. */
  data class TouchCapabilityStatus(val capability: TouchCapability) : Payload

  /**
   * The presets currently bound to each earbud's touch sensor: the reply to
   * [Command.GetAssignablePresets] (`0xf7`), or the earbuds' own notify (`0xf9`, [notify] set) that
   * follows every write, applied or refused.
   */
  data class AssignablePresetsStatus(
      val left: AssignablePreset?,
      val right: AssignablePreset?,
      val notify: Boolean = false,
  ) : Payload

  /**
   * The per-gesture functions of every preset: the reply to [Command.GetTouchExtSettings] (`0xfb`)
   * or the notify (`0xfd`, [notify] set) after a [Command.SetTouchExtSettings].
   */
  data class TouchExtStatus(val settings: TouchExtSettings, val notify: Boolean = false) : Payload

  /**
   * The voice assistant setting: `[0xf7, 0x04, value]` as a reply, `[0xf9, 0x04, value]` as notify.
   */
  data class VoiceAssistantStatus(val value: VoiceAssistant, val notify: Boolean = false) : Payload

  /**
   * The earbuds show an alert: `[0x99, 0x00, messageType, actionType]`, libmdr's
   * `AlertNotifyParamFixedMessage`. [alert] is the message type (see [AlertMessage]); [actionType]
   * is `null` for a value libmdr does not define.
   */
  data class AlertNotified(val alert: Int, val actionType: AlertActionType?) : Payload
}

/** Parses a frame's payload bytes; payload[0] is itself a payload-type discriminator. */
fun parsePayload(messageType: MessageType, bytes: ByteArray): Payload? {
  if (bytes.isEmpty()) return null
  return when (messageType) {
    MessageType.COMMAND1 -> parseCommand1(bytes)
    MessageType.COMMAND2 -> parseCommand2(bytes)
    else -> null
  }
}

private fun parseCommand1(bytes: ByteArray): Payload? =
    when (bytes[0].toInt() and 0xff) {
      PAYLOAD_INIT_REPLY -> parseInitReply(bytes)
      PAYLOAD_SUPPORT_FUNCTION_RET -> parseSupportedFunctions(bytes)
      PAYLOAD_BATTERY_LEVEL,
      PAYLOAD_BATTERY_LEVEL_NOTIFY -> parseBatteryLevel(bytes)
      PAYLOAD_LEA_NOTIFY -> parseLeaNotify(bytes)
      PAYLOAD_ANC_AVAILABILITY_NOTIFY -> parseAncAvailability(bytes)
      PAYLOAD_ANC_STATUS,
      PAYLOAD_ANC_STATUS_NOTIFY -> parseAncStatus(bytes)
      PAYLOAD_ALERT_NOTIFY -> parseAlertNotified(bytes)
      PAYLOAD_TAP_TELEMETRY -> parseTapTelemetry(bytes)
      PAYLOAD_TOUCH_CAPABILITY_RET -> parseTouchCapability(bytes)
      PAYLOAD_ASSIGNABLE_SETTINGS_RET -> parseSystemParam(bytes, notify = false)
      PAYLOAD_ASSIGNABLE_SETTINGS_NOTIFY -> parseSystemParam(bytes, notify = true)
      PAYLOAD_TOUCH_EXT_RET -> parseTouchExt(bytes, notify = false)
      PAYLOAD_TOUCH_EXT_NOTIFY -> parseTouchExt(bytes, notify = true)
      else -> null
    }

private fun parseCommand2(bytes: ByteArray): Payload? =
    when (bytes[0].toInt() and 0xff) {
      PAYLOAD_WEARING_STATUS_RET,
      PAYLOAD_WEARING_STATUS_NOTIFY -> parseWearingStatus(bytes)
      else -> null
    }

private fun parseInitReply(bytes: ByteArray): Payload.InitReply? {
  if (bytes.size != 8 || bytes[1] != SUPPORT_FUNCTION_FIXED_VALUE) return null
  val version =
      ((bytes[2].toInt() and 0xff) shl 24) or
          ((bytes[3].toInt() and 0xff) shl 16) or
          ((bytes[4].toInt() and 0xff) shl 8) or
          (bytes[5].toInt() and 0xff)
  return Payload.InitReply(
      protocolVersion = version,
      table1 = bytes[6] == ENABLE,
      table2 = bytes[7] == ENABLE,
  )
}

private fun parseBatteryLevel(bytes: ByteArray): Payload.BatteryLevel? {
  if (bytes.size < 5) return null
  val type = BatteryType.fromResponseByte(bytes[1]) ?: return null
  val info =
      when (type) {
        BatteryType.CASE -> EarbudsBattery.Case(percent = bytes[2].toInt() and 0xff)
        BatteryType.HEADPHONES ->
            EarbudsBattery.Buds(left = bytes[2].toInt() and 0xff, right = bytes[4].toInt() and 0xff)
      }
  return Payload.BatteryLevel(info)
}

private fun parseSupportedFunctions(bytes: ByteArray): Payload.SupportedFunctions? {
  if (bytes.size < 3 || bytes[1] != SUPPORT_FUNCTION_FIXED_VALUE) return null
  val count = bytes[2].toInt() and 0xff
  if (bytes.size != 3 + 2 * count) return null
  return Payload.SupportedFunctions((0 until count).mapTo(HashSet(count)) { bytes[3 + 2 * it] })
}

private fun parseLeaNotify(bytes: ByteArray): Payload? {
  if (bytes.size < 2) return null
  return when (bytes[1]) {
    LEA_TYPE_DISCONNECTING -> Payload.ControlChannelClosing
    LEA_TYPE_CHANGE_CONNECTION_PROFILE -> {
      if (bytes.size < 3) return null
      val transport = ControlTransport.fromByte(bytes[2]) ?: return null
      val address =
          if (bytes.size == 3 + BD_ADDRESS_TEXT_LENGTH) {
            String(bytes, 3, BD_ADDRESS_TEXT_LENGTH, Charsets.US_ASCII)
          } else {
            null
          }
      Payload.ControlTransportSwitch(transport, address)
    }
    else -> null
  }
}

/** `XX:XX:XX:XX:XX:XX`, the length of libmdr's `targetDeviceBdAddressOfAccessory`. */
private const val BD_ADDRESS_TEXT_LENGTH = 17

private fun parseAncAvailability(bytes: ByteArray): Payload.AncAvailability? {
  if (bytes.size != 3) return null
  val type = NcAsmType.fromByte(bytes[1]) ?: return null
  return Payload.AncAvailability(type, available = bytes[2] == ENABLE)
}

private fun parseAlertNotified(bytes: ByteArray): Payload.AlertNotified? {
  if (bytes.size != 4 || bytes[1] != ALERT_TYPE_FIXED_MESSAGE) return null
  return Payload.AlertNotified(
      alert = bytes[2].toInt() and 0xff,
      actionType = AlertActionType.fromByte(bytes[3]),
  )
}

private fun parseWearingStatus(bytes: ByteArray): Payload.WearingStatus? {
  if (bytes.size != 3 || bytes[1] != WEARING_STATUS_CHECKER) return null
  val state = WearState.fromCode(bytes[2].toInt() and 0xff) ?: return null
  return Payload.WearingStatus(state)
}

/**
 * Decodes an NC/ASM record, rejecting the shapes Sound Connect 13.4.0's validators reject (`fn0.f`
 * for [NcAsmType.DUAL], `fn0.g` for [NcAsmType.DUAL_NOISE_ADAPTATION]): a wrong size or an
 * out-of-range on/off, mode, focus-on-voice, noise-adaptation or sensitivity byte.
 */
private fun parseAncStatus(bytes: ByteArray): Payload.AncStatus? {
  if (bytes.size < 2) return null
  val type = NcAsmType.fromByte(bytes[1]) ?: return null
  if (bytes.size != type.recordSize) return null
  val on = bytes[3].asFlag() ?: return null
  val ambient = bytes[4].asFlag() ?: return null
  val focusOnVoice = bytes[5].asFlag() ?: return null
  val mode =
      when {
        !on -> AncMode.OFF
        ambient -> AncMode.AMBIENT_SOUND
        else -> AncMode.NOISE_CANCELLING
      }
  val settings =
      NcAsmSettings(
          mode = mode,
          focusOnVoice = focusOnVoice,
          ambientLevel = bytes[6].toInt() and 0xff,
      )
  return when (type) {
    NcAsmType.DUAL -> Payload.AncStatus(type, settings)
    NcAsmType.DUAL_NOISE_ADAPTATION -> {
      val noiseAdaptive = bytes[7].asFlag() ?: return null
      val sensitivity = NoiseAdaptiveSensitivity.fromByte(bytes[8]) ?: return null
      Payload.AncStatus(
          type,
          settings.copy(noiseAdaptive = noiseAdaptive, noiseAdaptiveSensitivity = sensitivity),
      )
    }
  }
}

private fun Byte.asFlag(): Boolean? =
    when (this.toInt()) {
      0 -> false
      1 -> true
      else -> null
    }

/**
 * Decodes a `0xc9` telemetry record's embedded ASCII event name. A physical gesture (`"keyLTap"`,
 * `"keyRHold"`, ...) becomes [Payload.TapTriggered]; an in-ear change (`"lUnitWear"`,
 * `"rUnitRemove"`, ...) becomes [Payload.WearEvent]. Other names this dataType carries, such as the
 * resulting local operation (`"opPlay"`, `"opNext"`, ...), parse to `null`: this app only acts on
 * the gesture itself.
 *
 * The length-prefix byte's position varies by record: one byte before the string for `"key*"`
 * records, two for `"op*"`/other records (both shapes were observed live for the same dataType), so
 * both offsets are tried.
 */
private fun parseTapTelemetry(bytes: ByteArray): Payload? {
  for (lengthPos in intArrayOf(2, 3)) {
    if (bytes.size <= lengthPos) continue
    val length = bytes[lengthPos].toInt() and 0xff
    val start = lengthPos + 1
    if (start + length > bytes.size) continue
    val name = String(bytes, start, length, Charsets.US_ASCII)
    if (name.any { it.code !in 0x21..0x7e }) continue // not a clean ASCII token at this offset
    return TapGesture.fromWireName(name)?.let { Payload.TapTriggered(it) } ?: parseWearEvent(name)
  }
  return null
}

/**
 * The wear record names: `lUnitRemove` and `rUnitWear` are seen on a WF-1000XM6; libmdr
 * (`HeadphonesV2T1.cpp`, `HandleLogParamT1`) matches the bare `unitRemove`/`unitWear`, which carry
 * no side.
 */
private fun parseWearEvent(name: String): Payload.WearEvent? {
  val side =
      when (name.firstOrNull()) {
        'l' -> EarbudSide.LEFT
        'r' -> EarbudSide.RIGHT
        else -> null
      }
  return when (if (side == null) name else name.substring(1).replaceFirstChar { it.lowercase() }) {
    "unitWear" -> Payload.WearEvent(side, worn = true)
    "unitRemove" -> Payload.WearEvent(side, worn = false)
    else -> null
  }
}

/**
 * Routes `[0xf7 | 0xf9, type, ...]`: type 0x03 is the touch preset pair, type 0x04 the voice
 * assistant.
 */
private fun parseSystemParam(bytes: ByteArray, notify: Boolean): Payload? {
  if (bytes.size < 3) return null
  return when (bytes[1]) {
    ASSIGNABLE_SETTINGS_PARAM_ID -> parseAssignablePresetsStatus(bytes, notify)
    VOICE_ASSISTANT_PARAM_ID -> Payload.VoiceAssistantStatus(VoiceAssistant(bytes[2]), notify)
    else -> null
  }
}

private fun parseAssignablePresetsStatus(
    bytes: ByteArray,
    notify: Boolean,
): Payload.AssignablePresetsStatus? {
  if (bytes.size < 5) return null
  return Payload.AssignablePresetsStatus(
      AssignablePreset.fromByte(bytes[3]),
      AssignablePreset.fromByte(bytes[4]),
      notify,
  )
}

/** Reads a record from [start] and requires it to use every byte; `null` on any shortfall. */
private inline fun <T : Any> readRecord(
    bytes: ByteArray,
    start: Int,
    parse: RecordReader.() -> T?,
): T? {
  val reader = RecordReader(bytes, start)
  val result =
      try {
        reader.parse()
      } catch (_: IndexOutOfBoundsException) {
        null
      }
  return if (result != null && reader.atEnd) result else null
}

private class RecordReader(private val bytes: ByteArray, private var pos: Int) {
  val atEnd: Boolean
    get() = pos == bytes.size

  fun byte(): Byte = bytes[pos++]

  fun u8(): Int = byte().toInt() and 0xff

  fun entry(): TouchActionEntry? {
    val action = TouchAction.fromByte(byte()) ?: return null
    val function = TouchFunction.fromByte(byte()) ?: return null
    return TouchActionEntry(action, function)
  }
}

/**
 * `[0xf1, 0x03, nKeys, (key, type, defaultPreset, nPresets, (preset, nFixed, nCustomisable, fixed x
 * nFixed, customisable x nCustomisable) x nPresets) x nKeys]`, with a fixed entry `(action,
 * function)` and a customisable one `(action, defaultFunction, nFunctions, function x nFunctions)`.
 * Both counts come before both lists. From libmdr's `AssignableSettingsPresetCapability::Read`
 * (MIT) and decoded from a real WF-1000XM6 reply.
 */
private fun parseTouchCapability(bytes: ByteArray): Payload.TouchCapabilityStatus? {
  if (bytes.size < 3 || bytes[1] != ASSIGNABLE_SETTINGS_PARAM_ID) return null
  return readRecord(bytes, start = 2) {
    val keys =
        List(u8()) {
          val key = TouchKey.fromByte(byte()) ?: return@readRecord null
          val type = TouchKeyType.fromByte(byte()) ?: return@readRecord null
          val defaultPreset = AssignablePreset.fromByte(byte()) ?: return@readRecord null
          val presets =
              List(u8()) {
                val preset = AssignablePreset.fromByte(byte()) ?: return@readRecord null
                val fixedCount = u8()
                val customisableCount = u8()
                val fixed = List(fixedCount) { entry() ?: return@readRecord null }
                val customisable =
                    List(customisableCount) {
                      val action = TouchAction.fromByte(byte()) ?: return@readRecord null
                      val default = TouchFunction.fromByte(byte()) ?: return@readRecord null
                      val functions =
                          List(u8()) {
                            TouchFunction.fromByte(byte()) ?: return@readRecord null
                          }
                      TouchCustomisableAction(action, default, functions)
                    }
                TouchPresetCapability(preset, fixed, customisable)
              }
          TouchKeyCapability(key, type, defaultPreset, presets)
        }
    Payload.TouchCapabilityStatus(TouchCapability(keys))
  }
}

/**
 * `[0xfb | 0xfd, 0x03, n, (preset, nPairs, (action, function) x nPairs) x n]`, libmdr's
 * `SystemRetExtParamAssignableSettings`; confirmed on a real WF-1000XM6.
 */
private fun parseTouchExt(bytes: ByteArray, notify: Boolean): Payload.TouchExtStatus? {
  if (bytes.size < 3 || bytes[1] != ASSIGNABLE_SETTINGS_PARAM_ID) return null
  return readRecord(bytes, start = 2) {
    val presets =
        List(u8()) {
          val preset = AssignablePreset.fromByte(byte()) ?: return@readRecord null
          val actions = List(u8()) { entry() ?: return@readRecord null }
          TouchExtPreset(preset, actions)
        }
    Payload.TouchExtStatus(TouchExtSettings(presets), notify)
  }
}
