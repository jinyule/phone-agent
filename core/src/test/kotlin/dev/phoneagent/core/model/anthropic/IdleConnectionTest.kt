package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.Part
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.minutes

/**
 * By default the adapter keeps no idle connection (model-layer §3.1): a server or middlebox that
 * closes a connection between two requests cannot fail the next one, which OkHttp would otherwise
 * send on the dead connection (it checks an idle connection only after 10 s) and, with its own
 * retries off, not resend.
 */
class IdleConnectionTest {
    private val server = ClosingServer(Kit.TEXT_REPLY)

    @AfterEach
    fun stop() = server.close()

    @Test
    fun `a connection the server closed after its reply does not fail the next request`() =
        runTest(timeout = TEST_LIMIT) {
            val model = Kit.adapters().model(Kit.profile(server.base), Kit.MODEL, Kit.CAPABILITIES, Kit.blobs())
            assertEquals(listOf(Part.Text("Hi")), model.complete(Kit.request()).parts)
            assertTrue(server.closed.tryAcquire(HANG_S, TimeUnit.SECONDS), "the server closed the first connection")
            assertEquals(listOf(Part.Text("Hi")), model.complete(Kit.request()).parts)
            assertEquals(2, server.requests.get(), "each request reached the server once")
        }

    /**
     * HTTP/1.1 on 127.0.0.1 that answers the first request of each connection with [body] (SSE)
     * and then closes that connection, without saying so in the response; [closed] gets a permit
     * after each close. [close] closes the listener and the connection being answered, if any, and
     * fails unless the thread serving them ended within [HANG_S].
     */
    private class ClosingServer(
        private val body: String,
    ) : AutoCloseable {
        private val listener = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
        val closed = Semaphore(0)
        val requests = AtomicInteger()
        val base = "http://127.0.0.1:${listener.localPort}"

        /** The connection being answered; [close] closes it, or [serve] does on seeing the listener closed. */
        @Volatile
        private var current: Socket? = null

        private val acceptor = thread(name = "closing-server", isDaemon = true) { serve() }

        private fun serve() {
            while (serveOne()) closed.release()
        }

        /** Answers the next connection and closes it; false once [close] closed the listener. */
        private fun serveOne(): Boolean {
            val connection =
                try {
                    listener.accept()
                } catch (expectedStop: SocketException) {
                    // close() ends a blocked accept(): the test is over.
                    return false
                }
            current = connection
            // close() may have run between the accept and the line above, and seen no connection to close.
            if (listener.isClosed) connection.close()
            try {
                connection.use(::answer)
            } catch (cut: SocketException) {
                // close() cut the connection while it was read or written. No test here has the client break one.
                if (!listener.isClosed) throw cut
            }
            return !listener.isClosed
        }

        private fun answer(connection: Socket) {
            val input = BufferedInputStream(connection.getInputStream())
            val headers = generateSequence { line(input) }.takeWhile { it.isNotEmpty() }.toList()
            val length =
                headers.firstNotNullOfOrNull {
                    CONTENT_LENGTH
                        .matchEntire(it)
                        ?.groupValues
                        ?.get(1)
                        ?.toInt()
                }
            input.readNBytes(length ?: 0)
            requests.incrementAndGet()
            val bytes = body.toByteArray()
            val head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${bytes.size}\r\n\r\n"
            connection.getOutputStream().apply {
                write(head.toByteArray())
                write(bytes)
                flush()
            }
        }

        /** One header line without its CRLF; the headers end with an empty one. */
        private fun line(input: InputStream): String? {
            val line = StringBuilder()
            while (true) {
                when (val next = input.read()) {
                    -1 -> return line.toString().ifEmpty { null }
                    '\n'.code -> return line.toString().removeSuffix("\r")
                    else -> line.append(next.toChar())
                }
            }
        }

        override fun close() {
            listener.close()
            current?.close()
            acceptor.join(TimeUnit.SECONDS.toMillis(HANG_S))
            assertFalse(acceptor.isAlive) {
                "the server's thread did not end: ${acceptor.state} at ${acceptor.stackTrace.take(FRAMES_SHOWN)}"
            }
        }
    }

    private companion object {
        /** Only ends a run that hangs: the wait returns as soon as the server closed the connection. */
        const val HANG_S = 120L
        const val BACKLOG = 4

        /** How many frames of a server thread left running a failure shows. */
        const val FRAMES_SHOWN = 3
        val CONTENT_LENGTH = Regex("(?i)content-length:\\s*(\\d+)")
    }
}

/** The whole test, longer than [IdleConnectionTest.HANG_S]: a run that hangs ends at the shorter wait. */
private val TEST_LIMIT = 3.minutes
