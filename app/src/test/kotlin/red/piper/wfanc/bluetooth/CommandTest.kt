package red.piper.wfanc.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CommandTest {

  private fun decode(bytes: ByteArray): Frame {
    val decoder = FrameDecoder()
    var frame: Frame? = null
    for (b in bytes) frame = decoder.feed(b) ?: frame
    return checkNotNull(frame)
  }

  @Test
  fun `Init sends the two-byte handshake payload on COMMAND1`() {
    assertEquals(MessageType.COMMAND1, Command.Init.messageType)
    assertArrayEquals(byteArrayOf(0, 0), Command.Init.payload())
  }

  @Test
  fun `Ack carries no payload and uses the ACK message type`() {
    val ack = Command.Ack(respondingToSeq = 5)
    assertEquals(MessageType.ACK, ack.messageType)
    assertArrayEquals(ByteArray(0), ack.payload())
  }

  @Test
  fun `buildCommand echoes one minus the acked sequence number, wrapped mod 256`() {
    val frame = decode(buildCommand(Command.Ack(respondingToSeq = 5), seqNumber = 99))
    assertEquals(252, frame.seqNum) // (1 - 5).mod(256) == 252
  }

  @Test
  fun `buildCommand uses the outbound sequence counter for non-Ack commands`() {
    val frame = decode(buildCommand(Command.GetAncStatus, seqNumber = 7))
    assertEquals(7, frame.seqNum)
  }

  @Test
  fun `SetAnc rejects an ambient level outside 0 to 20`() {
    assertThrows(IllegalArgumentException::class.java) {
      Command.SetAnc(mode = AncMode.OFF, ambientLevel = 21)
    }
    assertThrows(IllegalArgumentException::class.java) {
      Command.SetAnc(mode = AncMode.OFF, ambientLevel = -1)
    }
  }

  @Test
  fun `SetAnc payload encodes off, noise cancelling and ambient sound distinctly`() {
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 0, 0, 0, 20),
        Command.SetAnc(mode = AncMode.OFF).payload(),
    )
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 1, 0, 0, 20),
        Command.SetAnc(mode = AncMode.NOISE_CANCELLING).payload(),
    )
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 1, 1, 0, 20),
        Command.SetAnc(mode = AncMode.AMBIENT_SOUND).payload(),
    )
  }

  @Test
  fun `SetAnc payload encodes the voice-passthrough flag and ambient level`() {
    val payload =
        Command.SetAnc(
                mode = AncMode.AMBIENT_SOUND,
                ambientVoicePassthrough = true,
                ambientLevel = 12,
            )
            .payload()
    assertArrayEquals(byteArrayOf(0x68, 0x17, 1, 1, 1, 1, 12), payload)
  }

  @Test
  fun `GetAncStatus and GetBatteryStatus payloads carry only their opcode and selector`() {
    assertArrayEquals(byteArrayOf(0x66, 0x17), Command.GetAncStatus.payload())
    assertArrayEquals(
        byteArrayOf(0x22, 0x1),
        Command.GetBatteryStatus(BatteryType.HEADPHONES).payload(),
    )
    assertArrayEquals(byteArrayOf(0x22, 0xa), Command.GetBatteryStatus(BatteryType.CASE).payload())
  }

  @Test
  fun `GetAssignablePresets payload carries only the opcode and the combined param id`() {
    assertArrayEquals(byteArrayOf(0xf6.toByte(), 0x03), Command.GetAssignablePresets.payload())
  }

  @Test
  fun `EnableTapTelemetry payload turns on the time-series operation log`() {
    assertArrayEquals(byteArrayOf(0xc4.toByte(), 0x01, 0x00), Command.EnableTapTelemetry.payload())
  }

  @Test
  fun `SetAssignablePresets payload writes both sides into one combined record`() {
    assertArrayEquals(
        byteArrayOf(0xf8.toByte(), 0x03, 0x02, 0x35, 0x20),
        Command.SetAssignablePresets(
                left = AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS,
                right = AssignablePreset.PLAYBACK_CONTROL,
            )
            .payload(),
    )
    assertArrayEquals(
        byteArrayOf(0xf8.toByte(), 0x03, 0x02, 0xff.toByte(), 0xff.toByte()),
        Command.SetAssignablePresets(
                left = AssignablePreset.NO_FUNCTION,
                right = AssignablePreset.NO_FUNCTION,
            )
            .payload(),
    )
  }
}
