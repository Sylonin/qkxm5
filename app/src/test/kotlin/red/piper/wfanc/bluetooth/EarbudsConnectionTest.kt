package red.piper.wfanc.bluetooth

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Plays the earbuds' end of an RFCOMM link: a queue the connection reads, a log it writes. */
private class FakeTransport {
  private val inbound = LinkedBlockingQueue<Int>()
  val closeCount = AtomicInteger()

  private val lock = Any()
  private val decoder = FrameDecoder()

  /** Every frame the connection wrote, in order. */
  val sent = CopyOnWriteArrayList<Frame>()

  val input =
      object : InputStream() {
        override fun read(): Int = inbound.take().takeIf { it >= 0 } ?: -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
          val first = inbound.take()
          if (first < 0) return -1
          b[off] = first.toByte()
          var count = 1
          while (count < len) {
            val next = inbound.poll() ?: break
            if (next < 0) break
            b[off + count++] = next.toByte()
          }
          return count
        }
      }

  val output =
      object : OutputStream() {
        override fun write(b: Int) {
          synchronized(lock) { decoder.feed(b.toByte())?.let { sent += it } }
        }
      }

  fun connection(ackTimeoutMillis: Long = 1_000, maxResends: Int = 3) =
      EarbudsConnection(
          input,
          output,
          {
            closeCount.incrementAndGet()
            inbound.put(-1)
          },
          ackTimeoutMillis,
          maxResends,
      )

  /** The earbuds send [frame]. */
  fun deliver(frame: ByteArray) = frame.forEach { inbound.put(it.toInt() and 0xff) }

  fun ack(seq: Int) = deliver(encodeFrame(MessageType.ACK, seq, ByteArray(0)))

  fun data(seq: Int, vararg payload: Int, kind: MessageType = MessageType.COMMAND1) =
      deliver(encodeFrame(kind, seq, ByteArray(payload.size) { payload[it].toByte() }))

  fun endOfStream() = inbound.put(-1)
}

class EarbudsConnectionTest {
  private val battery = intArrayOf(0x23, 0x0a, 42, 0, 0)

  /**
   * Collects payloads in the background until the connection closes. A collector of a SharedFlow
   * never ends by itself, and runBlocking would wait for it forever.
   */
  private fun CoroutineScope.collectPayloads(
      connection: EarbudsConnection,
      into: MutableList<Payload>,
  ) {
    val collector =
        launch(start = CoroutineStart.UNDISPATCHED) { connection.payloads.collect { into += it } }
    launch {
      connection.closed.await()
      collector.cancel()
    }
  }

  private suspend fun until(what: String, condition: () -> Boolean) {
    try {
      withTimeout(3_000) { while (!condition()) delay(5) }
    } catch (e: Exception) {
      fail("timed out waiting for $what")
    }
  }

  @Test
  fun `send finishes on the ACK with the other sequence number and flips the counter`() =
      runBlocking {
        val link = FakeTransport()
        val connection = link.connection()
        val first = async { connection.send(Command.Init) }
        until("the first frame") { link.sent.size == 1 }
        assertEquals(0, link.sent[0].seqNum)

        link.ack(1)
        first.await()

        val second = async { connection.send(Command.GetSupportFunctions) }
        until("the second frame") { link.sent.size == 2 }
        assertEquals(1, link.sent[1].seqNum)
        link.ack(0)
        second.await()
        connection.close()
      }

  @Test
  fun `send ignores an ACK that carries the outbound sequence number`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection(ackTimeoutMillis = 80, maxResends = 1)

    // supervisorScope: the failing send must not cancel the test body before it is inspected.
    val result = runCatching {
      supervisorScope {
        val sending = async { connection.send(Command.Init) }
        until("the first frame") { link.sent.size == 1 }
        link.ack(0) // stale: a valid ACK for outbound seq 0 carries 1
        sending.await()
      }
    }

    assertTrue(result.exceptionOrNull() is IOException)
    assertEquals(2, link.sent.size)
  }

  @Test
  fun `send resends identical bytes until ACKed`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection(ackTimeoutMillis = 80, maxResends = 5)

    val sending = async { connection.send(Command.GetAncStatus(NcAsmType.DUAL)) }
    until("one resend") { link.sent.size >= 2 }
    link.ack(1)
    sending.await()

    assertTrue(link.sent.size >= 2)
    assertTrue(link.sent.all { it.seqNum == 0 })
    assertTrue(link.sent.all { it.payload.contentEquals(link.sent[0].payload) })
    connection.close()
  }

  @Test
  fun `send closes the connection and throws after the resends run out`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection(ackTimeoutMillis = 40, maxResends = 2)

    val failure = runCatching { connection.send(Command.Init) }.exceptionOrNull()

    assertTrue(failure is IOException)
    assertEquals(3, link.sent.size) // the first write and two resends
    assertTrue(connection.closed.await() is IOException)
    assertTrue(link.closeCount.get() >= 1)
  }

  @Test
  fun `an inbound data frame is ACKed with the mirrored sequence number and delivered`() =
      runBlocking {
        val link = FakeTransport()
        val connection = link.connection()
        val received = CopyOnWriteArrayList<Payload>()
        collectPayloads(connection, received)

        link.data(5, *battery)
        until("the payload") { received.isNotEmpty() }

        assertEquals(EarbudsBattery.Case(42), (received.single() as Payload.BatteryLevel).info)
        val ack = link.sent.single()
        assertEquals(MessageType.ACK, ack.kind)
        assertEquals(252, ack.seqNum) // (1 - 5) mod 256
        assertArrayEquals(ByteArray(0), ack.payload)
        connection.close()
      }

  @Test
  fun `a retransmitted frame is ACKed again but delivered once`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection()
    val received = CopyOnWriteArrayList<Payload>()
    collectPayloads(connection, received)

    link.data(7, *battery)
    link.data(7, *battery) // same sequence number: the earbuds did not see our ACK
    link.data(0, 0x23, 0x01, 80, 0, 65)
    until("three ACKs") { link.sent.size == 3 }
    until("both distinct payloads") { received.size == 2 }
    delay(50)

    assertEquals(2, received.size)
    assertTrue(link.sent.all { it.kind == MessageType.ACK })
    assertEquals(listOf(250, 250, 1), link.sent.map { it.seqNum })
    connection.close()
  }

  @Test
  fun `an init reply is delivered even when its sequence number repeats`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection()
    val received = CopyOnWriteArrayList<Payload>()
    collectPayloads(connection, received)
    val initReply = intArrayOf(0x01, 0x00, 0x03, 0x00, 0x30, 0x33, 0x00, 0x00)

    link.data(0, *battery)
    link.data(0, *initReply)
    until("both payloads") { received.size == 2 }

    assertTrue(received[1] is Payload.InitReply)
    connection.close()
  }

  @Test
  fun `a data frame of kind COMMON is ACKed but not parsed, an ACK is never ACKed`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection()
    val received = CopyOnWriteArrayList<Payload>()
    collectPayloads(connection, received)

    link.data(2, *battery, kind = MessageType.COMMON)
    until("the ACK") { link.sent.size == 1 }
    link.ack(1) // nothing in flight: ignored without a reply
    link.data(3, *battery) // a following frame proves the reader is still alive
    until("the payload") { received.size == 1 }

    assertEquals(listOf(MessageType.ACK, MessageType.ACK), link.sent.map { it.kind })
    assertEquals(1, received.size)
    connection.close()
  }

  @Test
  fun `a frame of unknown kind gets no ACK`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection()
    val received = CopyOnWriteArrayList<Payload>()
    collectPayloads(connection, received)
    val unknown =
        encodeFrame(MessageType.COMMAND1, 4, byteArrayOf(0x01)).also {
          it[1] = 0x7f
          it[it.size - 2] = (it[it.size - 2] + (0x7f - 0x0c)).toByte()
        }

    link.deliver(unknown)
    link.data(5, *battery)
    until("the payload") { received.size == 1 }

    assertEquals(1, link.sent.size)
    assertEquals(252, link.sent.single().seqNum)
    connection.close()
  }

  @Test
  fun `the connection reports a clean close when the stream ends`() = runBlocking {
    val link = FakeTransport()
    val connection = link.connection()

    link.endOfStream()

    assertEquals(null, withTimeout(3_000) { connection.closed.await() })
  }
}
