package red.piper.wfanc.bluetooth

import java.io.ByteArrayOutputStream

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

/**
 * Message type discriminator carried in byte 2 of every frame.
 *
 * [requiresAck] mirrors Sound Connect's `DataType.ackRequired()` (jadx `DataType.java`): every data
 * kind must be acknowledged, an ACK never is. The SHOT kinds (0x10, 0x12, 0x19, 0x1a, 0x1c, 0x1d,
 * 0x1e) are fire-and-forget and the app does not parse them, so they are not listed. Large MDR data
 * (0x2c) is acknowledged but not parsed.
 */
enum class MessageType(val byte: Byte, val requiresAck: Boolean) {
  ACK(0x1, requiresAck = false),
  COMMAND1(0xc, requiresAck = true),
  COMMON(0xd, requiresAck = true),
  COMMAND2(0xe, requiresAck = true),
  LARGE_COMMAND1(0x2c, requiresAck = true),
  ;

  companion object {
    fun fromByte(byte: Byte): MessageType? = entries.firstOrNull { it.byte == byte }
  }
}

/**
 * A fully decoded, unescaped frame received from the earbuds. [FrameDecoder] only returns frames
 * whose checksum and length field are consistent.
 */
data class Frame(
    val kind: MessageType?,
    val seqNum: Int,
    val payload: ByteArray,
)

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

/** Longest unescaped frame body the decoder keeps; the earbuds' largest replies are far smaller. */
private const val MAX_FRAME_BODY = 4096

/** Bytes of a frame body that are not payload: kind, seq, 4-byte length, checksum. */
private const val FRAME_OVERHEAD = 7

/**
 * Incrementally decodes the byte-stuffed, length-prefixed frame format described above. Feed raw
 * bytes as they arrive off the socket; [feed] returns a completed [Frame] once one full message has
 * been received, or `null` while more bytes are still needed.
 *
 * The decoder resynchronises instead of failing, like Sound Connect's frame reader (jadx
 * `bm0/a.java`): bytes outside a frame are skipped until the next HEADER, a frame ends at the first
 * TRAILER, and a frame with a bad checksum or a length field that does not match the bytes received
 * is dropped. Because HEADER and TRAILER never appear unescaped inside a frame, a HEADER seen
 * mid-frame means the previous frame lost its tail, so a new frame starts there. A frame body
 * longer than [MAX_FRAME_BODY] is abandoned. [onDrop] gets a short reason for every dropped frame.
 */
class FrameDecoder(private val onDrop: (reason: String) -> Unit = {}) {
  private val buffer = ByteArrayOutputStream(64)
  private var inFrame = false
  private var pendingEscape = false

  fun feed(rawByte: Byte): Frame? {
    if (rawByte == HEADER) {
      if (inFrame) onDrop("frame interrupted by a new header after ${buffer.size()} bytes")
      startFrame()
      return null
    }
    if (!inFrame) return null
    if (rawByte == TRAILER) return finishFrame()

    if (pendingEscape) {
      pendingEscape = false
      buffer.write(rawByte.toInt() or ESCAPE_UNMASK)
    } else if (rawByte == ESCAPE) {
      pendingEscape = true
      return null
    } else {
      buffer.write(rawByte.toInt())
    }

    if (buffer.size() > MAX_FRAME_BODY) {
      onDrop("frame longer than $MAX_FRAME_BODY bytes")
      reset()
    }
    return null
  }

  private fun finishFrame(): Frame? {
    val danglingEscape = pendingEscape
    val body = buffer.toByteArray()
    reset()
    if (danglingEscape) {
      onDrop("escape byte right before the trailer")
      return null
    }
    if (body.size < FRAME_OVERHEAD) {
      onDrop("frame of ${body.size} bytes is shorter than the header")
      return null
    }
    val checksumAt = body.size - 1
    if (checksum(body.copyOfRange(0, checksumAt)) != body[checksumAt]) {
      onDrop("bad checksum")
      return null
    }
    val length =
        ((body[2].toInt() and 0xff) shl 24) or
            ((body[3].toInt() and 0xff) shl 16) or
            ((body[4].toInt() and 0xff) shl 8) or
            (body[5].toInt() and 0xff)
    if (length != body.size - FRAME_OVERHEAD) {
      onDrop("length field $length does not match ${body.size - FRAME_OVERHEAD} payload bytes")
      return null
    }
    return Frame(
        kind = MessageType.fromByte(body[0]),
        seqNum = body[1].toInt() and 0xff,
        payload = body.copyOfRange(6, checksumAt),
    )
  }

  private fun startFrame() {
    reset()
    inFrame = true
  }

  private fun reset() {
    buffer.reset()
    inFrame = false
    pendingEscape = false
  }
}
