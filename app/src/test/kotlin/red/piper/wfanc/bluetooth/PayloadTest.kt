package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadTest {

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
  fun `parses ANC status, including the unsolicited notify variant`() {
    val off =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x67, 0, 0, 0, 0, 0, 0)) as Payload.AncStatus
    assertEquals(AncMode.OFF, off.mode)

    val nc =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x67, 0, 0, 1, 0, 0, 5)) as Payload.AncStatus
    assertEquals(AncMode.NOISE_CANCELLING, nc.mode)
    assertEquals(5, nc.ambientLevel)

    val ambient =
        parsePayload(MessageType.COMMAND1, byteArrayOf(0x69, 0, 0, 1, 1, 1, 15))
            as Payload.AncStatus
    assertEquals(AncMode.AMBIENT_SOUND, ambient.mode)
    assertTrue(ambient.voicePassthrough)
    assertEquals(15, ambient.ambientLevel)
  }

  @Test
  fun `returns null for a too-short ANC status payload`() {
    assertNull(parsePayload(MessageType.COMMAND1, byteArrayOf(0x67, 0, 0, 0, 0)))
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
