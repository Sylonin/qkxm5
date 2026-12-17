package red.piper.wfanc.bluetooth

import android.bluetooth.BluetoothSocket
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import red.piper.wfanc.DebugLog

private const val TAG = "EarbudsConnection"

/**
 * How long [EarbudsConnection.send] waits for an ACK before it resends the frame. Sound Connect
 * resends after 750 ms (jadx `wl0/c.java`, `n(DataType, byte[], long, int)`).
 */
internal const val ACK_TIMEOUT_MILLIS = 750L

/** How often [EarbudsConnection.send] resends a frame before it gives up, as in Sound Connect. */
internal const val MAX_RESENDS = 10

/** How long [request] waits for a reply. */
internal const val REQUEST_TIMEOUT_MS = 3_000L

/** The Init (protocol info) reply is exempt from the duplicate check; see [handleFrame]. */
private const val OPCODE_INIT_REPLY: Byte = 0x01

/**
 * Owns one connected transport to a supported model and speaks Sony's frame protocol (see
 * [Framing.kt][encodeFrame]) over it. Production code builds it from a [BluetoothSocket] with
 * [over]; tests pass plain streams.
 *
 * The reliability rules are Sound Connect's (jadx `wl0/c.java`, `bm0/a.java`) and libmdr's
 * (`Headphones.cpp`, MIT):
 * - One command is in flight at a time ([sendMutex]). It is resent unchanged (same sequence number)
 *   every [ackTimeoutMillis] up to [maxResends] times; after that the connection is closed with an
 *   [IOException].
 * - The outbound sequence number alternates 0, 1, 0, 1. An ACK carries the other number, so only an
 *   ACK with `1 - outbound seq` counts. Any other ACK is stale and ignored. The outbound number
 *   flips only on a valid ACK.
 * - Every inbound data frame is ACKed before it is parsed ([MessageType.requiresAck]). A frame with
 *   the same sequence number as the previous inbound frame is a retransmission: it is ACKed again
 *   but not delivered twice.
 */
class EarbudsConnection(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeTransport: () -> Unit,
    private val ackTimeoutMillis: Long = ACK_TIMEOUT_MILLIS,
    private val maxResends: Int = MAX_RESENDS,
) : AutoCloseable {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val writeMutex = Mutex()
  private val sendMutex = Mutex()

  private val _payloads = MutableSharedFlow<Payload>(extraBufferCapacity = 16)
  val payloads: SharedFlow<Payload> = _payloads.asSharedFlow()

  private val _closed = CompletableDeferred<Throwable?>()

  /** Completes when the connection ends, with the causing error (or `null` if closed cleanly). */
  val closed: Deferred<Throwable?>
    get() = _closed

  /** The ACK the in-flight [send] is waiting for: its sequence number and the completion signal. */
  private class PendingAck(val expectedSeq: Int) {
    val received = CompletableDeferred<Unit>()
  }

  @Volatile private var pendingAck: PendingAck? = null
  private var seqNumber = 0
  private var lastInboundSeq = -1
  private val readerJob: Job = scope.launch { readLoop() }

  /**
   * Sends [command] and suspends until the earbuds acknowledge it. The frame is resent every
   * [ackTimeoutMillis] up to [maxResends] times. When that runs out the connection is closed with
   * an error and an [IOException] is thrown.
   */
  suspend fun send(command: Command) {
    sendMutex.withLock {
      val bytes = buildCommand(command, seqNumber)
      val pending = PendingAck(expectedSeq = seqNumber xor 1)
      pendingAck = pending
      try {
        for (attempt in 0..maxResends) {
          if (attempt > 0) {
            DebugLog.d(TAG) { "no ACK for ${command::class.simpleName}, resend $attempt" }
          }
          writeFrame(bytes)
          if (withTimeoutOrNull(ackTimeoutMillis) { pending.received.await() } != null) {
            seqNumber = pending.expectedSeq
            return
          }
        }
      } catch (e: CancellationException) {
        // The frame may already be on the wire. Give its ACK a moment so the sequence number
        // stays in step for the next command, as Sound Connect does on interrupt.
        withContext(NonCancellable) {
          if (withTimeoutOrNull(ackTimeoutMillis) { pending.received.await() } != null) {
            seqNumber = pending.expectedSeq
          }
        }
        throw e
      } catch (e: IOException) {
        finish(e)
        throw e
      } finally {
        pendingAck = null
      }
      val failure =
          IOException(
              "earbuds did not acknowledge ${command::class.simpleName} after $maxResends resends"
          )
      finish(failure)
      throw failure
    }
  }

  override fun close() = finish(null)

  private fun finish(failure: Throwable?) {
    // First, so the cause given here wins over the reader's own result when the transport closes.
    _closed.complete(failure)
    readerJob.cancel()
    runCatching { closeTransport() }
  }

  private suspend fun CoroutineScope.readLoop() {
    val decoder = FrameDecoder { reason -> DebugLog.d(TAG) { "dropped frame: $reason" } }
    val chunk = ByteArray(512)
    var failure: Throwable? = null
    try {
      while (isActive) {
        val read = input.read(chunk)
        if (read < 0) break
        for (i in 0 until read) {
          val frame = decoder.feed(chunk[i]) ?: continue
          handleFrame(frame)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: IOException) {
      failure = e
    } catch (e: Exception) {
      Log.e(TAG, "reader stopped on an unexpected error", e)
      failure = e
    } finally {
      runCatching { closeTransport() }
      _closed.complete(failure)
    }
  }

  private suspend fun handleFrame(frame: Frame) {
    val kind = frame.kind
    if (kind == null) {
      DebugLog.d(TAG) { "ignored frame of unknown kind, seq=${frame.seqNum}" }
      return
    }
    if (kind == MessageType.ACK) {
      onAck(frame.seqNum)
      return
    }
    // ACK before anything else, even for kinds the parser does not know: an unacknowledged frame
    // makes the earbuds resend it and hold up their own queue. A failed write ends the connection.
    if (kind.requiresAck) {
      writeFrame(buildCommand(Command.Ack(respondingToSeq = frame.seqNum), seqNumber = 0))
    }
    val exempt = kind == MessageType.COMMAND1 && frame.payload.firstOrNull() == OPCODE_INIT_REPLY
    if (frame.seqNum == lastInboundSeq && !exempt) {
      DebugLog.d(TAG) { "dropped duplicate $kind frame, seq=${frame.seqNum}" }
      return
    }
    lastInboundSeq = frame.seqNum

    if (kind != MessageType.COMMAND1 && kind != MessageType.COMMAND2) return
    DebugLog.d(TAG) {
      "raw $kind payload=${frame.payload.joinToString(" ") { "%02x".format(it) }}"
    }
    val payload =
        try {
          parsePayload(kind, frame.payload)
        } catch (e: RuntimeException) {
          Log.w(TAG, "could not parse $kind payload", e)
          null
        }
    payload?.let { _payloads.emit(it) }
  }

  private fun onAck(seq: Int) {
    val pending = pendingAck
    if (pending == null || seq != pending.expectedSeq) {
      DebugLog.d(TAG) { "ignored stale ACK, seq=$seq, expected=${pending?.expectedSeq}" }
      return
    }
    pending.received.complete(Unit)
  }

  private suspend fun writeFrame(bytes: ByteArray) = writeMutex.withLock {
    output.write(bytes)
    output.flush()
  }

  companion object {
    /** Opens the protocol over an already connected RFCOMM [socket]. */
    fun over(socket: BluetoothSocket) =
        EarbudsConnection(socket.inputStream, socket.outputStream, socket::close)
  }
}

/**
 * Sends [command] and waits up to [timeoutMillis] for the first reply of type [T] that [accept]
 * takes, or throws an [IOException]. [onSubscription] sends the request only once a collector is
 * attached, so the reply can't arrive and be dropped before we start listening for it.
 */
internal suspend inline fun <reified T : Payload> EarbudsConnection.request(
    command: Command,
    timeoutMillis: Long = REQUEST_TIMEOUT_MS,
    crossinline accept: (T) -> Boolean = { true },
): T =
    withTimeoutOrNull(timeoutMillis) {
      payloads.onSubscription { send(command) }.filterIsInstance<T>().first { accept(it) }
    } ?: throw IOException("no ${T::class.simpleName} reply to ${command::class.simpleName}")
