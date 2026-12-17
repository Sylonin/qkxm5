package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadTest {
  private fun parse(vararg bytes: Int): Payload? =
      parsePayload(MessageType.COMMAND1, ByteArray(bytes.size) { bytes[it].toByte() })

  private fun parse2(vararg bytes: Int): Payload? =
      parsePayload(MessageType.COMMAND2, ByteArray(bytes.size) { bytes[it].toByte() })

  /** Hex like `"f1 03 02"` to bytes, for captures copied from the earbuds. */
  private fun hex(text: String): IntArray = text.trim().split(' ').map { it.toInt(16) }.toIntArray()

  @Test
  fun `parses only COMMAND1 and COMMAND2 frames`() {
    assertNull(parsePayload(MessageType.ACK, byteArrayOf(0x1)))
    assertNull(parsePayload(MessageType.COMMON, byteArrayOf(0x1)))
    assertNull(parsePayload(MessageType.LARGE_COMMAND1, byteArrayOf(0x1)))
    assertNull(parse2(0x1)) // table 2 has no init reply
  }

  @Test
  fun `returns null for an empty payload`() {
    assertNull(parsePayload(MessageType.COMMAND1, ByteArray(0)))
  }

  @Test
  fun `parses the init replies a real WF-1000XM6 and WF-1000XM5 sent`() {
    assertEquals(
        Payload.InitReply(protocolVersion = 0x03003033, table1 = true, table2 = true),
        parse(*hex("01 00 03 00 30 33 00 00")),
    )
    assertEquals(
        Payload.InitReply(protocolVersion = 0x03003018, table1 = true, table2 = true),
        parse(*hex("01 00 03 00 30 18 00 00")),
    )
    // The table flags are EnableDisable, so 1 means "not supported".
    assertEquals(
        Payload.InitReply(protocolVersion = 0x03003033, table1 = true, table2 = false),
        parse(*hex("01 00 03 00 30 33 00 01")),
    )
  }

  @Test
  fun `rejects an init reply of the wrong size or with a foreign marker`() {
    assertNull(parse(0x01))
    assertNull(parse(*hex("01 00 03 00 30 33 00")))
    assertNull(parse(*hex("01 01 03 00 30 33 00 00")))
  }

  @Test
  fun `parses case and headphone battery levels, including the unsolicited notify variant`() {
    val case =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x23, 0xa, 42, 0, 0)) as Payload.BatteryLevel
    assertEquals(EarbudsBattery.Case(42), case.info)

    val notifyCase =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x25, 0xa, 42, 0, 0)) as Payload.BatteryLevel
    assertEquals(EarbudsBattery.Case(42), notifyCase.info)

    val buds =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x23, 0x1, 80, 0, 65))
            as Payload.BatteryLevel
    assertEquals(EarbudsBattery.Buds(left = 80, right = 65), buds.info)
  }

  @Test
  fun `accepts 0x9 as a synonym for the headphones battery type in replies`() {
    val buds =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x23, 0x9, 80, 0, 65))
            as Payload.BatteryLevel
    assertEquals(EarbudsBattery.Buds(left = 80, right = 65), buds.info)
  }

  @Test
  fun `returns null for a battery payload with an unknown type byte or too few bytes`() {
    assertNull(parsePayload(MessageType.COMMAND1, byteArrayOf(0x23, 0x5, 0, 0, 0)))
    assertNull(parsePayload(MessageType.COMMAND1, byteArrayOf(0x23, 0x1, 80)))
  }

  @Test
  fun `parses the dual NC ASM record, including the unsolicited notify variant`() {
    assertEquals(
        Payload.AncStatus(NcAsmType.DUAL, NcAsmSettings(AncMode.OFF, ambientLevel = 0)),
        parse(0x67, 0x17, 1, 0, 0, 0, 0),
    )
    assertEquals(
        Payload.AncStatus(
            NcAsmType.DUAL,
            NcAsmSettings(AncMode.NOISE_CANCELLING, ambientLevel = 5),
        ),
        parse(0x67, 0x17, 1, 1, 0, 0, 5),
    )
    assertEquals(
        Payload.AncStatus(
            NcAsmType.DUAL,
            NcAsmSettings(AncMode.AMBIENT_SOUND, focusOnVoice = true, ambientLevel = 15),
        ),
        parse(0x69, 0x17, 1, 1, 1, 1, 15),
    )
  }

  @Test
  fun `parses the noise-adaptation NC ASM record a real WF-1000XM6 sent`() {
    // austin-karren/xmbuds, knowledge/xm6-mdr-reads.md: 66 19 -> 67 19 01 01 01 00 14 01 00
    assertEquals(
        Payload.AncStatus(
            NcAsmType.DUAL_NOISE_ADAPTATION,
            NcAsmSettings(AncMode.AMBIENT_SOUND, ambientLevel = 20, noiseAdaptive = true),
        ),
        parse(0x67, 0x19, 1, 1, 1, 0, 0x14, 1, 0),
    )
    assertEquals(
        Payload.AncStatus(
            NcAsmType.DUAL_NOISE_ADAPTATION,
            NcAsmSettings(
                AncMode.NOISE_CANCELLING,
                ambientLevel = 20,
                noiseAdaptiveSensitivity = NoiseAdaptiveSensitivity.HIGH,
            ),
        ),
        parse(0x69, 0x19, 1, 1, 0, 0, 0x14, 0, 1),
    )
    // The same XM6 answers 66 17 with an all-zero record; it parses, so only its type tells
    // consumers to ignore it.
    assertEquals(NcAsmType.DUAL, (parse(0x67, 0x17, 0, 0, 0, 0, 0) as Payload.AncStatus).type)
  }

  @Test
  fun `rejects NC ASM records of the wrong size, an unknown type or out-of-range fields`() {
    assertNull(parse(0x67, 0x17, 1, 0, 0))
    assertNull(parse(0x67, 0x17, 1, 1, 0, 0, 20, 0))
    assertNull(parse(0x67, 0x19, 1, 1, 1, 0, 20, 1))
    assertNull(parse(0x67, 0x30, 2)) // the XM6's NC/ambient toggle record, not modeled
    assertNull(parse(0x67, 0x17, 1, 2, 0, 0, 20))
    assertNull(parse(0x67, 0x17, 1, 1, 1, 2, 20))
    assertNull(parse(0x67, 0x19, 1, 1, 1, 0, 20, 2, 0))
    assertNull(parse(0x67, 0x19, 1, 1, 1, 0, 20, 1, 3))
  }

  @Test
  fun `parses the support-function list a real WF-1000XM6 sent`() {
    // austin-karren/xmbuds, knowledge/xm6-mdr-reads.md, firmware 2.0.5
    val capture =
        listOf(
                "07 00 31 10 FF 12 FF 13 FF 14 FF 15 FF 16 FF 17 FF 23 FF 25 38 11 FF 27 FF",
                "29 FF 2A FF 92 FF 57 13 56 FF 6D 0B 71 02 90 FF A1 14 C1 FF C2 FF E2 1D F1 3A",
                "FC 0D F6 35 F9 43 D1 3D D4 3B 94 FF 40 30 42 3C 44 FF FF 2F 2B 36 19 FF F3 28",
                "E6 0E E7 1C D2 22 EB 10 B7 17 FD 2D B6 1F B0 44 B2 45 B8 21 34 41 F4 25",
            )
            .joinToString(" ")
            .split(' ')
            .map { it.toInt(16) }
            .toIntArray()
    val functions = (parse(*capture) as Payload.SupportedFunctions).functionTypes
    assertEquals(49, functions.size)
    assertTrue(0x6d.toByte() in functions) // NC/ASM with noise adaptation
    assertTrue(0xc2.toByte() in functions) // time-series operation log (tap telemetry)
    assertTrue(0xf3.toByte() in functions) // assignable touch-sensor settings
    assertEquals(
        NcAsmType.DUAL_NOISE_ADAPTATION,
        NcAsmType.fromSupportedFunctions(functions),
    )
  }

  @Test
  fun `rejects a support-function list whose size disagrees with its count`() {
    assertNull(parse(0x07, 0x00, 2, 0x6b, 0xff))
    assertNull(parse(0x07, 0x00, 1, 0x6b, 0xff, 0x00))
    assertNull(parse(0x07, 0x01, 1, 0x6b, 0xff))
    assertEquals(Payload.SupportedFunctions(emptySet()), parse(0x07, 0x00, 0))
  }

  @Test
  fun `parses the battery records a real WF-1000XM6 sent`() {
    // austin-karren/xmbuds, knowledge/xm6-mdr-reads.md: 22 01 and 22 0A, the requests this app
    // sends
    assertEquals(
        Payload.BatteryLevel(EarbudsBattery.Buds(left = 85, right = 84)),
        parse(0x23, 0x01, 0x55, 0x00, 0x54, 0x00),
    )
    assertEquals(
        Payload.BatteryLevel(EarbudsBattery.Case(percent = 48)),
        parse(0x23, 0x0a, 0x30, 0x00, 0x1e),
    )
  }

  @Test
  fun `BatteryType maps its request byte and accepts the 0x9 response synonym`() {
    assertEquals(BatteryType.HEADPHONES, BatteryType.fromResponseByte(0x1))
    assertEquals(BatteryType.HEADPHONES, BatteryType.fromResponseByte(0x9))
    assertEquals(BatteryType.CASE, BatteryType.fromResponseByte(0xa))
    assertNull(BatteryType.fromResponseByte(0x5))
  }

  @Test
  fun `parses tap telemetry key records as TapTriggered, both length-prefix shapes`() {
    // "keyLTap": length byte immediately follows the 0x01 record-type byte
    val tap =
        parsePayload(
            MessageType.COMMAND1,
            byteArrayOf(0xc9.toByte(), 0x01, 0x07) +
                "keyLTap".toByteArray(Charsets.US_ASCII) +
                byteArrayOf(0, 0),
        )
            as Payload.TapTriggered
    assertEquals(TapGesture.LEFT_TAP, tap.gesture)

    // "keyRDoubleTap"
    val doubleTap =
        parsePayload(
            MessageType.COMMAND1,
            byteArrayOf(0xc9.toByte(), 0x01, 0x0d) +
                "keyRDoubleTap".toByteArray(Charsets.US_ASCII) +
                byteArrayOf(0, 0),
        )
            as Payload.TapTriggered
    assertEquals(TapGesture.RIGHT_DOUBLE_TAP, doubleTap.gesture)
  }

  @Test
  fun `ignores op records and unrelated telemetry, only key records yield TapTriggered`() {
    // "opPlay": length byte is one further in (00 06) than the key* shape (07)
    assertNull(
        parsePayload(
            MessageType.COMMAND1,
            byteArrayOf(0xc9.toByte(), 0x01, 0x00, 0x06) +
                "opPlay".toByteArray(Charsets.US_ASCII) +
                byteArrayOf(0),
        )
    )
    assertNull(
        parsePayload(
            MessageType.COMMAND1,
            byteArrayOf(0xc9.toByte(), 0x01, 0x0a) + "rUnitWear".toByteArray(Charsets.US_ASCII),
        )
    )
  }

  @Test
  fun `parses the wear records of the telemetry log as WearEvent`() {
    fun record(name: String) =
        parsePayload(
            MessageType.COMMAND1,
            byteArrayOf(0xc9.toByte(), 0x01, name.length.toByte()) +
                name.toByteArray(Charsets.US_ASCII) +
                byteArrayOf(0, 0),
        )

    assertEquals(Payload.WearEvent(EarbudSide.LEFT, worn = false), record("lUnitRemove"))
    assertEquals(Payload.WearEvent(EarbudSide.RIGHT, worn = true), record("rUnitWear"))
    // libmdr matches the bare names, which carry no side.
    assertEquals(Payload.WearEvent(null, worn = true), record("unitWear"))
    assertEquals(Payload.WearEvent(null, worn = false), record("unitRemove"))
  }

  @Test
  fun `parses the combined left right assignable-presets record, reply and notify`() {
    val status =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0xf7.toByte(), 0x03, 0x02, 0x35, 0x20))
            as Payload.AssignablePresetsStatus
    assertEquals(AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS, status.left)
    assertEquals(AssignablePreset.PLAYBACK_CONTROL, status.right)
    assertEquals(false, status.notify)

    val notify = parse(0xf9, 0x03, 0x02, 0x20, 0x72) as Payload.AssignablePresetsStatus
    assertEquals(AssignablePreset.PLAYBACK_CONTROL, notify.left)
    assertEquals(AssignablePreset.CUSTOM2, notify.right)
    assertEquals(true, notify.notify)
  }

  @Test
  fun `parses the voice assistant setting, reply and notify`() {
    assertEquals(
        Payload.VoiceAssistantStatus(VoiceAssistant.VOICE_RECOGNITION, notify = false),
        parse(0xf7, 0x04, 0x30),
    )
    val off = parse(0xf9, 0x04, 0xff) as Payload.VoiceAssistantStatus
    assertTrue(off.value.isOff)
    assertTrue(off.notify)
  }

  @Test
  fun `parses the touch capability a WF-1000XM6 reports`() {
    // Built from the decoded XM6 reply: left key 0 default 35 with presets 35, 20, 71, ff; right
    // key 1 default 20 with presets 35, 20, 72, ff. Layout: libmdr
    // AssignableSettingsPresetCapability.
    val capability =
        (parse(*Xm6Touch.capabilityBytes()) as Payload.TouchCapabilityStatus).capability

    assertEquals(2, capability.keys.size)
    val left = capability.forSide(EarbudSide.LEFT)!!
    assertEquals(TouchKeyType.TOUCH_SENSOR, left.type)
    assertEquals(AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS, left.defaultPreset)
    assertEquals(
        listOf(
            AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS,
            AssignablePreset.PLAYBACK_CONTROL,
            AssignablePreset.CUSTOM1,
            AssignablePreset.NO_FUNCTION,
        ),
        left.presets.map { it.preset },
    )
    val custom1 = left.preset(AssignablePreset.CUSTOM1)!!
    assertEquals(
        listOf(
            TouchAction.SINGLE_TAP,
            TouchAction.DOUBLE_TAP,
            TouchAction.TRIPLE_TAP,
            TouchAction.LONG_PRESS_DURING_ACTIVATE,
        ),
        custom1.customisableActions.map { it.action },
    )
    assertEquals(
        TouchFunction.NC_ASM,
        custom1.customisable(TouchAction.SINGLE_TAP)!!.defaultFunction,
    )
    assertTrue(
        TouchFunction.QUICK_ATTENTION in
            custom1.customisable(TouchAction.LONG_PRESS_DURING_ACTIVATE)!!.functions
    )
    val right = capability.forSide(EarbudSide.RIGHT)!!
    assertEquals(AssignablePreset.PLAYBACK_CONTROL, right.defaultPreset)
    assertEquals(
        listOf(
            AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS,
            AssignablePreset.PLAYBACK_CONTROL,
            AssignablePreset.CUSTOM2,
            AssignablePreset.NO_FUNCTION,
        ),
        right.presets.map { it.preset },
    )
  }

  @Test
  fun `rejects a touch capability that ends early or has trailing bytes`() {
    val bytes = Xm6Touch.capabilityBytes()
    assertNull(parse(*bytes.copyOf(bytes.size - 1)))
    assertNull(parse(*(bytes + 0x00)))
  }

  @Test
  fun `parses the per-gesture touch settings a WF-1000XM6 reports and notifies`() {
    val original = parse(*Xm6Touch.originalExtBytes()) as Payload.TouchExtStatus
    assertEquals(false, original.notify)
    assertEquals(Xm6Touch.originalExt(), original.settings)
    assertEquals(
        TouchFunction.QUICK_ATTENTION,
        original.settings.function(
            AssignablePreset.CUSTOM1,
            TouchAction.LONG_PRESS_DURING_ACTIVATE,
        ),
    )

    val echo =
        parse(0xfd, *Xm6Touch.originalExtBytes().copyOfRange(1, 27)) as Payload.TouchExtStatus
    assertEquals(true, echo.notify)
  }

  @Test
  fun `rejects a touch settings record with a wrong count or an unknown function`() {
    val bytes = Xm6Touch.originalExtBytes()
    assertNull(parse(*bytes.copyOf(bytes.size - 1)))
    assertNull(parse(0xfb, 0x03, 0x01, 0x71, 0x01, 0x00, 0x7e)) // function 0x7e does not exist
  }

  @Test
  fun `parses the wear status of table 2 and maps each code to both sides`() {
    assertEquals(
        Payload.WearingStatus(WearState(left = true, right = true)),
        parse2(0xf3, 0x00, 0x00),
    )
    assertEquals(
        Payload.WearingStatus(WearState(left = false, right = true)),
        parse2(0xf3, 0x00, 0x02),
    )
    assertEquals(
        Payload.WearingStatus(WearState(left = true, right = false)),
        parse2(0xf5, 0x00, 0x03),
    )
    assertEquals(
        Payload.WearingStatus(WearState(left = false, right = false)),
        parse2(0xf3, 0x00, 0x04),
    )
    assertEquals(Payload.WearingStatus(WearState.UNKNOWN), parse2(0xf3, 0x00, 0x01))
    assertNull(parse2(0xf3, 0x00, 0x09))
    assertNull(parse2(0xf3, 0x01, 0x00))
    assertNull(parse2(0xf3, 0x00))
  }

  @Test
  fun `parses the alert a WF-1000XM6 asks, with its action type`() {
    assertEquals(
        Payload.AlertNotified(
            AlertMessage.DISABLE_VOICE_ASSISTANT_SENSOR,
            AlertActionType.POSITIVE_NEGATIVE,
        ),
        parse(0x99, 0x00, 0x0f, 0x01),
    )
    assertEquals(
        Payload.AlertNotified(0x65, AlertActionType.CONFIRMATION_ONLY),
        parse(0x99, 0x00, 0x65, 0x00),
    )
    // An action type this app does not know still reaches the caller, as null.
    assertEquals(Payload.AlertNotified(0x0f, null), parse(0x99, 0x00, 0x0f, 0x07))
    assertNull(parse(0x99, 0x01, 0x0f, 0x01)) // not the fixed-message alert type
    assertNull(parse(0x99, 0x00, 0x0f))
  }

  @Test
  fun `parses the notify that the earbuds close the control channel`() {
    assertEquals(Payload.ControlChannelClosing, parse(0x49, 0x0f))
  }

  @Test
  fun `parses the notify that asks for another control transport`() {
    val address = "AA:BB:CC:DD:EE:FF".toByteArray(Charsets.US_ASCII).map { it.toInt() }
    assertEquals(
        Payload.ControlTransportSwitch(ControlTransport.BLE_GATT, "AA:BB:CC:DD:EE:FF"),
        parse(0x49, 0x0e, 0x01, *address.toIntArray()),
    )
    // Without the address bytes the request still names the transport.
    assertEquals(
        Payload.ControlTransportSwitch(ControlTransport.SPP, null),
        parse(0x49, 0x0e, 0x00),
    )
    assertNull(parse(0x49, 0x0e, 0x07)) // unknown transport
    assertNull(parse(0x49, 0x05))
  }

  @Test
  fun `parses the noise control availability notify without treating it as a mode`() {
    assertEquals(
        Payload.AncAvailability(NcAsmType.DUAL_NOISE_ADAPTATION, available = false),
        parse(0x65, 0x19, 0x01),
    )
    assertEquals(
        Payload.AncAvailability(NcAsmType.DUAL_NOISE_ADAPTATION, available = true),
        parse(0x65, 0x19, 0x00),
    )
    assertNull(parse(0x65, 0x19))
  }

  @Test
  fun `parses the NC ASM notify a WF-1000XM6 sent with one earbud out as Ambient Sound`() {
    // Seen live: asked for Noise Cancelling with the left bud out, the buds switched to Ambient.
    val status = parse(0x69, 0x19, 0x00, 0x01, 0x01, 0x00, 0x14, 0x00, 0x00) as Payload.AncStatus
    assertEquals(AncMode.AMBIENT_SOUND, status.settings.mode)
    assertEquals(20, status.settings.ambientLevel)
  }

  @Test
  fun `returns null for a preset record with an unknown param id or too few bytes`() {
    assertNull(
        parsePayload(MessageType.COMMAND1, byteArrayOf(0xf7.toByte(), 0x05, 0x02, 0x35, 0x20))
    )
    assertNull(parsePayload(MessageType.COMMAND1, byteArrayOf(0xf7.toByte(), 0x03, 0x02, 0x35)))
  }
}
