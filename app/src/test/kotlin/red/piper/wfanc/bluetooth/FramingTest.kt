package red.piper.wfanc.bluetooth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingTest {

    private fun decodeAll(bytes: ByteArray): Frame {
        val decoder = FrameDecoder()
        var frame: Frame? = null
        for (b in bytes) frame = decoder.feed(b) ?: frame
        return checkNotNull(frame) { "decoder never completed a frame" }
    }

    @Test
    fun `round-trips a simple command frame`() {
        val payload = byteArrayOf(0x68, 0x17, 1, 1, 0, 0, 20)
        val encoded = encodeFrame(MessageType.COMMAND1, seqNumber = 3, payload = payload)
        val frame = decodeAll(encoded)

        assertEquals(MessageType.COMMAND1, frame.kind)
        assertEquals(3, frame.seqNum)
        assertArrayEquals(payload, frame.payload)
        assertTrue(frame.checksumValid)
    }

    @Test
    fun `escapes and unescapes header, trailer and escape bytes appearing in the payload`() {
        val payload = byteArrayOf(0x3e /* HEADER */, 0x3c /* TRAILER */, 0x3d /* ESCAPE */, 0x00)
        val encoded = encodeFrame(MessageType.COMMAND2, seqNumber = 0, payload = payload)
        val frame = decodeAll(encoded)

        assertArrayEquals(payload, frame.payload)
        assertTrue(frame.checksumValid)
    }

    @Test
    fun `flips checksumValid to false when the checksum byte is corrupted`() {
        val encoded = encodeFrame(MessageType.COMMAND1, seqNumber = 0, payload = byteArrayOf(0x01, 0x02))
        // Checksum is the second-to-last wire byte (last is the trailer); corrupt it without
        // touching the payload bytes themselves.
        encoded[encoded.size - 2] = (encoded[encoded.size - 2] + 1).toByte()

        val frame = decodeAll(encoded)
        assertFalse(frame.checksumValid)
        assertArrayEquals(byteArrayOf(0x01, 0x02), frame.payload)
    }

    @Test(expected = FrameSyncException::class)
    fun `throws when the stream does not start with the frame header`() {
        FrameDecoder().feed(0x00)
    }

    @Test
    fun `MessageType round-trips its wire byte and rejects unknown ones`() {
        assertEquals(MessageType.ACK, MessageType.fromByte(0x1))
        assertEquals(MessageType.COMMAND1, MessageType.fromByte(0xc))
        assertEquals(MessageType.COMMAND2, MessageType.fromByte(0xe))
        assertNull(MessageType.fromByte(0x7f))
    }
}
