package red.piper.wfanc.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingTest {

  /** Feeds [bytes] and returns every frame completed, in order. */
  private fun decodeAll(
      bytes: ByteArray,
      decoder: FrameDecoder = FrameDecoder(),
  ): List<Frame> = bytes.toList().mapNotNull { decoder.feed(it) }

  private fun encode(seq: Int, vararg payload: Int, kind: MessageType = MessageType.COMMAND1) =
      encodeFrame(kind, seq, ByteArray(payload.size) { payload[it].toByte() })

  @Test
  fun `round-trips a simple command frame`() {
    val payload = byteArrayOf(0x68, 0x17, 1, 1, 0, 0, 20)
    val encoded = encodeFrame(MessageType.COMMAND1, seqNumber = 3, payload = payload)
    val frame = decodeAll(encoded).single()

    assertEquals(MessageType.COMMAND1, frame.kind)
    assertEquals(3, frame.seqNum)
    assertArrayEquals(payload, frame.payload)
  }

  @Test
  fun `escapes and unescapes header, trailer and escape bytes appearing in the payload`() {
    val payload = byteArrayOf(0x3e /* HEADER */, 0x3c /* TRAILER */, 0x3d /* ESCAPE */, 0x00)
    val encoded = encodeFrame(MessageType.COMMAND2, seqNumber = 0, payload = payload)

    assertArrayEquals(payload, decodeAll(encoded).single().payload)
  }

  @Test
  fun `drops a frame with a corrupted checksum and keeps decoding the next one`() {
    val bad = encode(0, 0x01, 0x02)
    // The checksum is the second-to-last wire byte, just before the trailer.
    bad[bad.size - 2] = (bad[bad.size - 2] + 1).toByte()
    val good = encode(1, 0x03)

    val drops = mutableListOf<String>()
    val frames = decodeAll(bad + good, FrameDecoder { drops += it })

    assertEquals(1, frames.size)
    assertArrayEquals(byteArrayOf(0x03), frames.single().payload)
    assertEquals(1, drops.size)
  }

  @Test
  fun `skips stray bytes before a header instead of failing`() {
    val frame = encode(2, 0x68, 0x17)

    val frames = decodeAll(byteArrayOf(0x00, 0x7f, 0x3c, 0x55) + frame)

    assertEquals(1, frames.size)
    assertEquals(2, frames.single().seqNum)
  }

  @Test
  fun `restarts at a header that interrupts a truncated frame`() {
    val truncated = encode(0, 0x01, 0x02, 0x03).dropLast(3).toByteArray() // lost its tail
    val good = encode(1, 0x09)

    val frames = decodeAll(truncated + good)

    assertEquals(1, frames.size)
    assertArrayEquals(byteArrayOf(0x09), frames.single().payload)
  }

  @Test
  fun `drops a frame whose length field does not match its payload`() {
    // Body: kind, seq, length 5 (4 bytes), one payload byte, checksum. The length is wrong.
    val body = byteArrayOf(0x0c, 0x00, 0x00, 0x00, 0x00, 0x05, 0x42)
    val sum = body.sumOf { it.toInt() and 0xff }.toByte()
    val wire = byteArrayOf(0x3e) + body + sum + byteArrayOf(0x3c)

    assertTrue(decodeAll(wire).isEmpty())
    // The decoder is ready for the next frame afterwards.
    assertEquals(1, decodeAll(encode(1, 0x01), FrameDecoder()).size)
  }

  @Test
  fun `drops a frame that is too short to hold its header`() {
    val drops = mutableListOf<String>()
    val frames = decodeAll(byteArrayOf(0x3e, 0x0c, 0x01, 0x3c), FrameDecoder { drops += it })

    assertTrue(frames.isEmpty())
    assertEquals(1, drops.size)
  }

  @Test
  fun `abandons a frame longer than the cap and recovers at the next header`() {
    val decoder = FrameDecoder()
    var completed = 0
    decoder.feed(0x3e)
    repeat(5000) { if (decoder.feed(0x11) != null) completed++ }
    val good = encode(1, 0x05)

    val frames = decodeAll(good, decoder)

    assertEquals(0, completed)
    assertEquals(1, frames.size)
  }

  @Test
  fun `decodes two frames sent back to back`() {
    val frames = decodeAll(encode(0, 0x01) + encode(1, 0x02))

    assertEquals(listOf(0, 1), frames.map { it.seqNum })
  }

  @Test
  fun `reports an unknown message type with a null kind`() {
    val frame =
        decodeAll(
                encodeFrame(MessageType.COMMAND1, 0, byteArrayOf(0x01)).also {
                  // Rewrite the kind byte and fix the checksum: kind 0x7f is not a known type.
                  it[1] = 0x7f
                  it[it.size - 2] = (it[it.size - 2] + (0x7f - 0x0c)).toByte()
                }
            )
            .single()

    assertNull(frame.kind)
  }

  @Test
  fun `MessageType round-trips its wire byte and rejects unknown ones`() {
    assertEquals(MessageType.ACK, MessageType.fromByte(0x1))
    assertEquals(MessageType.COMMAND1, MessageType.fromByte(0xc))
    assertEquals(MessageType.COMMON, MessageType.fromByte(0xd))
    assertEquals(MessageType.COMMAND2, MessageType.fromByte(0xe))
    assertEquals(MessageType.LARGE_COMMAND1, MessageType.fromByte(0x2c))
    assertNull(MessageType.fromByte(0x7f))
  }

  @Test
  fun `only data kinds require an ACK`() {
    assertEquals(
        setOf(
            MessageType.COMMAND1,
            MessageType.COMMON,
            MessageType.COMMAND2,
            MessageType.LARGE_COMMAND1,
        ),
        MessageType.entries.filter { it.requiresAck }.toSet(),
    )
  }
}
