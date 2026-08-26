package red.piper.wfanc.bluetooth

import java.io.ByteArrayOutputStream
import java.io.IOException

/*
 * Sony's "V2" headphone-control wire format, as reverse-engineered by
 * https://github.com/usering-around/sony-wf1000xm5-controller (sony-wf1000xm5/src/{lib,command,
 * frame_parser}.rs). A frame looks like:
 *
 *   HEADER | MessageType | SeqNum | 4-byte BE payload length | payload... | checksum | TRAILER
 *
 * Every byte between HEADER and TRAILER (i.e. everything but the two frame delimiters
 * themselves) is byte-stuffed: HEADER/TRAILER/ESCAPE bytes appearing in that range are replaced
 * with ESCAPE followed by (byte & ESCAPE_MASK), and undone on the way back in by OR-ing in the
 * bit ESCAPE_MASK clears. The checksum is a wrapping byte-sum over MessageType..payload
 * (excluding the header, the checksum byte itself, and the trailer).
 */

private const val HEADER: Byte = 0x3e
private const val TRAILER: Byte = 0x3c
private const val ESCAPE: Byte = 0x3d
private const val ESCAPE_MASK: Int = 0b11101111
private val ESCAPE_UNMASK: Int = ESCAPE_MASK.inv() and 0xff

/** Message type discriminator carried in byte 2 of every frame. */
enum class MessageType(val byte: Byte) {
    ACK(0x1),
    COMMAND1(0xc),
    COMMAND2(0xe),
    ;

    companion object {
        fun fromByte(byte: Byte): MessageType? = entries.firstOrNull { it.byte == byte }
    }
}

/** A fully decoded, unescaped frame received from the earbuds. */
data class Frame(val kind: MessageType?, val seqNum: Int, val payload: ByteArray, val checksumValid: Boolean)

/**
 * Thrown when the byte stream desyncs from a frame boundary (e.g. a dropped/garbled byte). The
 * connection can no longer be trusted once this happens and must be torn down and re-established.
 */
class FrameSyncException(message: String) : IOException(message)

private fun checksum(bytes: ByteArray): Byte {
    var sum = 0
    for (b in bytes) sum += b.toInt() and 0xff
    return sum.toByte()
}

/** Serializes [messageType]/[seqNumber]/[payload] into a full, escaped, checksummed wire frame. */
fun encodeFrame(messageType: MessageType, seqNumber: Int, payload: ByteArray): ByteArray {
    val body = ByteArray(6 + payload.size)
    body[0] = messageType.byte
    body[1] = seqNumber.toByte()
    val length = payload.size
    body[2] = (length ushr 24).toByte()
    body[3] = (length ushr 16).toByte()
    body[4] = (length ushr 8).toByte()
    body[5] = length.toByte()
    payload.copyInto(body, destinationOffset = 6)

    val out = ByteArrayOutputStream(body.size + 4)
    out.write(HEADER.toInt())
    for (b in body) out.writeEscaped(b)
    out.writeEscaped(checksum(body))
    out.write(TRAILER.toInt())
    return out.toByteArray()
}

private fun ByteArrayOutputStream.writeEscaped(byte: Byte) {
    if (byte == HEADER || byte == TRAILER || byte == ESCAPE) {
        write(ESCAPE.toInt())
        write(byte.toInt() and ESCAPE_MASK)
    } else {
        write(byte.toInt())
    }
}

/**
 * Incrementally decodes the byte-stuffed, length-prefixed frame format described above. Feed raw
 * bytes as they arrive off the socket; [feed] returns a completed [Frame] once one full message
 * has been received, or `null` while more bytes are still needed.
 */
class FrameDecoder {
    private val buffer = ByteArrayOutputStream(32)
    private var pendingEscape = false
    private var messageLength: Int? = null

    fun feed(rawByte: Byte): Frame? {
        var byte = rawByte
        if (pendingEscape) {
            byte = (byte.toInt() or ESCAPE_UNMASK).toByte()
            pendingEscape = false
        } else if (byte == ESCAPE) {
            pendingEscape = true
            return null
        }

        if (buffer.size() == 0 && byte != HEADER) {
            throw FrameSyncException(
                "expected frame header 0x%02x, got 0x%02x".format(HEADER.toInt() and 0xff, byte.toInt() and 0xff),
            )
        }
        buffer.write(byte.toInt())

        if (buffer.size() == 7) {
            val head = buffer.toByteArray()
            messageLength = ((head[3].toInt() and 0xff) shl 24) or
                ((head[4].toInt() and 0xff) shl 16) or
                ((head[5].toInt() and 0xff) shl 8) or
                (head[6].toInt() and 0xff)
        }

        // +7 for header..length, +2 for checksum+trailer.
        val needed = messageLength?.let { it + 7 + 2 - buffer.size() }
        return if (needed != null && needed <= 0) finishFrame() else null
    }

    private fun finishFrame(): Frame {
        val bytes = buffer.toByteArray()
        val kind = MessageType.fromByte(bytes[1])
        val seqNum = bytes[2].toInt() and 0xff
        val payload = bytes.copyOfRange(7, bytes.size - 2)
        val storedChecksum = bytes[bytes.size - 2]
        val computedChecksum = checksum(bytes.copyOfRange(1, bytes.size - 2))
        reset()
        return Frame(kind, seqNum, payload, checksumValid = storedChecksum == computedChecksum)
    }

    private fun reset() {
        buffer.reset()
        messageLength = null
        pendingEscape = false
    }
}
