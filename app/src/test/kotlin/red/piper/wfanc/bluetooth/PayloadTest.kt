package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadTest {
  private fun parse(vararg bytes: Int): Payload? =
      parsePayload(MessageType.COMMAND1, ByteArray(bytes.size) { bytes[it].toByte() })

  @Test
  fun `ignores anything that is not a COMMAND1 frame`() {
    assertNull(parsePayload(MessageType.COMMAND2, byteArrayOf(0x1)))
    assertNull(parsePayload(MessageType.ACK, byteArrayOf(0x1)))
  }

  @Test
  fun `returns null for an empty payload`() {
    assertNull(parsePayload(MessageType.COMMAND1, ByteArray(0)))
  }

  @Test
  fun `parses the init reply marker`() {
    assertEquals(Payload.InitReply, parsePayload(MessageType.COMMAND1, byteArrayOf(0x1)))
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
  fun `parses the combined left right assignable-presets record`() {
    val status =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0xf7.toByte(), 0x03, 0x02, 0x35, 0x20))
            as Payload.AssignablePresetsStatus
    assertEquals(AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS, status.left)
    assertEquals(AssignablePreset.PLAYBACK_CONTROL, status.right)
  }

  @Test
  fun `returns null for a preset record with an unknown param id or too few bytes`() {
    assertNull(
        parsePayload(MessageType.COMMAND1, byteArrayOf(0xf7.toByte(), 0x04, 0x02, 0x35, 0x20))
    )
    assertNull(parsePayload(MessageType.COMMAND1, byteArrayOf(0xf7.toByte(), 0x03, 0x02, 0x35)))
  }
}
