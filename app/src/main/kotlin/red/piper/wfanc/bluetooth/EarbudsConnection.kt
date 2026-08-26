package red.piper.wfanc.bluetooth

import android.bluetooth.BluetoothSocket
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns one connected [BluetoothSocket] to a WF-1000XM5 and speaks Sony's frame protocol
 * (see [Framing.kt][encodeFrame]) over it.
 *
 * The protocol is strictly ping-pong per direction: every command this class sends must be
 * acknowledged before the next is sent — [send] enforces that with [sendMutex] — while frames
 * the earbuds themselves initiate (status notifications) are acknowledged back immediately as
 * they arrive, independent of whatever outbound command may be in flight.
 */
class EarbudsConnection(private val socket: BluetoothSocket) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val sendMutex = Mutex()

    private val _payloads = MutableSharedFlow<Payload>(extraBufferCapacity = 16)
    val payloads: SharedFlow<Payload> = _payloads.asSharedFlow()

    private val _closed = CompletableDeferred<Throwable?>()

    /** Completes when the connection ends, with the causing error (or `null` if closed cleanly). */
    val closed: Deferred<Throwable?> get() = _closed

    private var pendingAck: CompletableDeferred<Int>? = null
    private var seqNumber = 0
    private val readerJob: Job = scope.launch { readLoop() }

    /** Sends [command] and suspends until the earbuds acknowledge it, or [timeoutMillis] elapses. */
    suspend fun send(command: Command, timeoutMillis: Long = 5_000): Unit = sendMutex.withLock {
        val ack = CompletableDeferred<Int>()
        pendingAck = ack
        writeFrame(buildCommand(command, seqNumber))
        val ackedSeq = withTimeoutOrNull(timeoutMillis) { ack.await() }
        pendingAck = null
        if (ackedSeq == null) {
            close()
            throw IOException("earbuds did not acknowledge ${command::class.simpleName} in time")
        }
    }

    override fun close() {
        readerJob.cancel()
        runCatching { socket.close() }
        _closed.complete(null)
    }

    private suspend fun CoroutineScope.readLoop() {
        val decoder = FrameDecoder()
        val chunk = ByteArray(512)
        var failure: Throwable? = null
        try {
            val input = socket.inputStream
            while (isActive) {
                val read = input.read(chunk)
                if (read < 0) break
                for (i in 0 until read) {
                    val frame = decoder.feed(chunk[i]) ?: continue
                    handleFrame(frame)
                }
            }
        } catch (e: IOException) {
            failure = e
        } finally {
            runCatching { socket.close() }
            _closed.complete(failure)
        }
    }

    private suspend fun handleFrame(frame: Frame) {
        if (!frame.checksumValid) return
        val kind = frame.kind ?: return
        when (kind) {
            MessageType.ACK -> pendingAck?.let {
                seqNumber = frame.seqNum
                it.complete(frame.seqNum)
            }

            MessageType.COMMAND1, MessageType.COMMAND2 -> {
                parsePayload(kind, frame.payload)?.let { _payloads.emit(it) }
                runCatching { writeFrame(buildCommand(Command.Ack(respondingToSeq = frame.seqNum), seqNumber = 0)) }
            }
        }
    }

    private suspend fun writeFrame(bytes: ByteArray) = writeMutex.withLock {
        socket.outputStream.write(bytes)
    }
}
