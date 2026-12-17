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
    val frame = decode(buildCommand(Command.GetAncStatus(NcAsmType.DUAL), seqNumber = 7))
    assertEquals(7, frame.seqNum)
  }

  @Test
  fun `SetAnc rejects an ambient level outside 0 to 20`() {
    assertThrows(IllegalArgumentException::class.java) {
      Command.SetAnc(NcAsmType.DUAL, NcAsmSettings(AncMode.OFF, ambientLevel = 21))
    }
    assertThrows(IllegalArgumentException::class.java) {
      Command.SetAnc(NcAsmType.DUAL, NcAsmSettings(AncMode.OFF, ambientLevel = -1))
    }
  }

  @Test
  fun `SetAnc payload encodes off, noise cancelling and ambient sound distinctly`() {
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 0, 0, 0, 20),
        Command.SetAnc(NcAsmType.DUAL, NcAsmSettings(AncMode.OFF)).payload(),
    )
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 1, 0, 0, 20),
        Command.SetAnc(NcAsmType.DUAL, NcAsmSettings(AncMode.NOISE_CANCELLING)).payload(),
    )
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 1, 1, 0, 20),
        Command.SetAnc(NcAsmType.DUAL, NcAsmSettings(AncMode.AMBIENT_SOUND)).payload(),
    )
  }

  @Test
  fun `SetAnc payload encodes focus on voice and the ambient level`() {
    val settings = NcAsmSettings(AncMode.AMBIENT_SOUND, focusOnVoice = true, ambientLevel = 12)
    assertArrayEquals(
        byteArrayOf(0x68, 0x17, 1, 1, 1, 1, 12),
        Command.SetAnc(NcAsmType.DUAL, settings).payload(),
    )
  }

  @Test
  fun `SetAnc noise-adaptation record appends Auto Ambient Sound and its sensitivity`() {
    assertArrayEquals(
        byteArrayOf(0x68, 0x19, 1, 1, 1, 0, 20, 1, 0),
        Command.SetAnc(
                NcAsmType.DUAL_NOISE_ADAPTATION,
                NcAsmSettings(AncMode.AMBIENT_SOUND, noiseAdaptive = true),
            )
            .payload(),
    )
    assertArrayEquals(
        byteArrayOf(0x68, 0x19, 1, 0, 0, 1, 7, 0, 2),
        Command.SetAnc(
                NcAsmType.DUAL_NOISE_ADAPTATION,
                NcAsmSettings(
                    AncMode.OFF,
                    focusOnVoice = true,
                    ambientLevel = 7,
                    noiseAdaptiveSensitivity = NoiseAdaptiveSensitivity.LOW,
                ),
            )
            .payload(),
    )
  }

  @Test
  fun `a mode change built from a reported XM6 record keeps every other field`() {
    // A real WF-1000XM6's answer to 66 19 (austin-karren/xmbuds, knowledge/xm6-mdr-reads.md).
    val reported =
        parsePayload(
            MessageType.COMMAND1,
            byteArrayOf(0x67, 0x19, 1, 1, 1, 0, 20, 1, 0),
        )
            as Payload.AncStatus
    val set = Command.SetAnc(reported.type, reported.settings.copy(mode = AncMode.NOISE_CANCELLING))
    assertArrayEquals(byteArrayOf(0x68, 0x19, 1, 1, 0, 0, 20, 1, 0), set.payload())
  }

  @Test
  fun `GetAncStatus asks for the given record and GetBatteryStatus for the given battery`() {
    assertArrayEquals(byteArrayOf(0x66, 0x17), Command.GetAncStatus(NcAsmType.DUAL).payload())
    assertArrayEquals(
        byteArrayOf(0x66, 0x19),
        Command.GetAncStatus(NcAsmType.DUAL_NOISE_ADAPTATION).payload(),
    )
    assertArrayEquals(
        byteArrayOf(0x22, 0x1),
        Command.GetBatteryStatus(BatteryType.HEADPHONES).payload(),
    )
    assertArrayEquals(byteArrayOf(0x22, 0xa), Command.GetBatteryStatus(BatteryType.CASE).payload())
  }

  @Test
  fun `GetSupportFunctions asks for the fixed-value function list`() {
    assertArrayEquals(byteArrayOf(0x06, 0x00), Command.GetSupportFunctions.payload())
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

  private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

  @Test
  fun `touch capability, ext and voice assistant reads use their wire opcodes`() {
    assertArrayEquals(bytes(0xf0, 0x03), Command.GetTouchCapability.payload())
    assertArrayEquals(bytes(0xfa, 0x03), Command.GetTouchExtSettings.payload())
    assertArrayEquals(bytes(0xf6, 0x04), Command.GetVoiceAssistant.payload())
    assertEquals(MessageType.COMMAND1, Command.GetTouchCapability.messageType)
  }

  @Test
  fun `SetTouchExtSettings writes the tested XM6 record byte for byte`() {
    // Confirmed on a WF-1000XM6: CUSTOM2 single tap -> no function, applied and echoed as fd 03.
    val changed =
        Xm6Touch.originalExt()
            .applying(
                listOf(
                    TouchExtChange(
                        AssignablePreset.CUSTOM2,
                        TouchAction.SINGLE_TAP,
                        TouchFunction.NO_FUNCTION,
                    )
                )
            )!!

    assertArrayEquals(
        bytes(
            0xfc,
            0x03,
            0x03,
            0x35,
            0x01,
            0x00,
            0x02,
            0x71,
            0x04,
            0x00,
            0x02,
            0x01,
            0x23,
            0x02,
            0x24,
            0x22,
            0x10,
            0x72,
            0x04,
            0x00,
            0x00,
            0x01,
            0x23,
            0x02,
            0x24,
            0x22,
            0x10,
        ),
        Command.SetTouchExtSettings(changed).payload(),
    )
  }

  @Test
  fun `SetTouchExtSettings of an unchanged read repeats the read body under the write opcode`() {
    val read = Xm6Touch.originalExtBytes()
    val expected = bytes(*read).also { it[0] = 0xfc.toByte() }

    assertArrayEquals(expected, Command.SetTouchExtSettings(Xm6Touch.originalExt()).payload())
  }

  @Test
  fun `SetVoiceAssistant writes the raw setting byte`() {
    assertArrayEquals(
        bytes(0xf8, 0x04, 0x30),
        Command.SetVoiceAssistant(VoiceAssistant.VOICE_RECOGNITION).payload(),
    )
    assertArrayEquals(
        bytes(0xf8, 0x04, 0xff),
        Command.SetVoiceAssistant(VoiceAssistant.OFF).payload(),
    )
    // A value this app does not know is written back unchanged.
    assertArrayEquals(
        bytes(0xf8, 0x04, 0x31),
        Command.SetVoiceAssistant(VoiceAssistant(0x31)).payload(),
    )
  }

  @Test
  fun `EnableAlerts and AnswerAlert use the fixed-message alert type`() {
    assertArrayEquals(bytes(0x94, 0x00, 0x00), Command.EnableAlerts.payload())
    // Seen on the XM6: the question 99 00 0f 01 is answered with 98 00 0f 01.
    assertArrayEquals(
        bytes(0x98, 0x00, 0x0f, 0x01),
        Command.AnswerAlert(AlertMessage.DISABLE_VOICE_ASSISTANT_SENSOR, positive = true).payload(),
    )
    assertArrayEquals(
        bytes(0x98, 0x00, 0x0f, 0x00),
        Command.AnswerAlert(AlertMessage.DISABLE_VOICE_ASSISTANT_SENSOR, positive = false)
            .payload(),
    )
  }

  @Test
  fun `GetWearingStatus is a table 2 command`() {
    assertEquals(MessageType.COMMAND2, Command.GetWearingStatus.messageType)
    assertArrayEquals(bytes(0xf2, 0x00), Command.GetWearingStatus.payload())
  }
}
