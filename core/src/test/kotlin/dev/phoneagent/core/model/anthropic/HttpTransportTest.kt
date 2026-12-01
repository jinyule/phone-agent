package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.anthropic.Kit.base
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes

class HttpTransportTest {
    private val server = Kit.loopbackServer()

    private val ioThread = Executors.newSingleThreadExecutor()
    private val io = ioThread.asCoroutineDispatcher()
    private val events = Events()
    private val client: OkHttpClient =
        AnthropicTimeouts()
            .client()
            .newBuilder()
            .eventListener(events)
            .build()

    /** A client whose pool keeps an idle connection for the next request. */
    private val keeping: OkHttpClient = AnthropicTimeouts(idleConnectionKeepAlive = 1.minutes).client()

    @AfterEach
    fun stop() {
        keeping.connectionPool.evictAll()
        ioThread.shutdownNow()
        server.close()
    }

    private fun request() = Request.Builder().url("${server.base()}/v1/x").build()

    private fun transport(http: OkHttpClient = client) = HttpTransport(http, io, AnthropicReplyLimits())

    /** Connections the pool holds that a call still owns. */
    private fun connectionsInUse() =
        client.connectionPool.connectionCount() - client.connectionPool.idleConnectionCount()

    @Test
    fun `a cancellation after execute returns but before the caller resumes releases the connection`() {
        server.enqueue(MockResponse.Builder().body("unread body").build())
        val caller = QueueDispatcher()
        val job =
            CoroutineScope(caller + Job()).launch {
                transport().send(request(), Redactor.SHAPES_ONLY) { it.maskedText() }
            }
        caller.runNext() // starts the call; the caller is now suspended while execute() runs on io
        val resume = caller.next() // queued once execute() has returned the response
        job.cancel() // cancelled before the caller gets the response
        resume.run()
        caller.runUntilIdle()
        assertTrue(job.isCancelled && job.isCompleted, "the caller saw the cancellation")
        assertTrue(events.canceled || events.released, "the call was cancelled or its connection released")
        assertEquals(0, connectionsInUse(), "no connection stays allocated to the abandoned call")
    }

    @Test
    fun `a normal exchange neither cancels the call nor keeps its connection`() =
        runBlocking {
            server.enqueue(MockResponse.Builder().body("ok").build())
            val text = transport().send(request(), Redactor.SHAPES_ONLY) { it.maskedText() }
            assertEquals("ok", text)
            assertFalse(events.canceled, "nothing cancels a call that finished")
            assertEquals(0, connectionsInUse())
        }

    @Test
    fun `a reader that fails still closes the response`() =
        runBlocking {
            server.enqueue(MockResponse.Builder().body("ok").build())
            val failure =
                assertThrows<IllegalStateException> {
                    transport().send(request(), Redactor.SHAPES_ONLY) { error("reader failed") }
                }
            assertEquals("reader failed", failure.message)
            assertEquals(0, connectionsInUse())
        }

    @Test
    fun `a validation error quoting what the server sent becomes fixed text without a cause`() =
        runBlocking {
            server.enqueue(
                MockResponse
                    .Builder()
                    .addHeader("X-Echo", ECHOED)
                    .body("ok")
                    .build(),
            )
            // Stands in for OkHttp rejecting a remote value: its message quotes the value.
            val validating =
                client
                    .newBuilder()
                    .addNetworkInterceptor { chain ->
                        val response = chain.proceed(chain.request())
                        throw IllegalArgumentException("Unexpected char in X-Echo: ${response.header("X-Echo")}")
                    }.build()
            // Any type: a failure message must not print the error before it is checked.
            val error =
                assertThrows<Throwable> {
                    transport(validating).send(request(), Redactor.SHAPES_ONLY) { it.maskedText() }
                }
            assertFalse(error.stackTraceToString().contains(ECHOED), "the error quotes the server")
            assertTrue(error is ModelError.BadResponse, "fails as a bad response")
            assertEquals("bad response: the server sent a response HTTP does not allow", error.message)
            assertNull(error.cause, "no cause carries the quote")
            assertTrue(events.canceled, "the call was cancelled, which closes its connection")
            assertEquals(0, connectionsInUse(), "no connection stays allocated to the failed call")
        }

    @Test
    fun `a reply past its limits is cancelled before it is closed`() =
        runBlocking {
            var closes = 0
            var cancelledAtClose: Boolean? = null
            val endless =
                client
                    .newBuilder()
                    .addInterceptor { chain ->
                        // A line that never ends; what its close sees of the call is recorded.
                        val body =
                            object : Source {
                                override fun read(
                                    sink: Buffer,
                                    byteCount: Long,
                                ): Long {
                                    check(closes == 0) { "read after close" }
                                    val count = minOf(byteCount, SEGMENT)
                                    sink.writeUtf8("x".repeat(count.toInt()))
                                    return count
                                }

                                override fun timeout(): Timeout = Timeout.NONE

                                override fun close() {
                                    closes++
                                    cancelledAtClose = chain.call().isCanceled()
                                }
                            }
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body.buffer().asResponseBody())
                            .build()
                    }.build()
            val error =
                assertThrows<ModelError.BadResponse> {
                    HttpTransport(endless, io, LIMITS).send(request(), Redactor.SHAPES_ONLY) { reply ->
                        while (true) reply.lines() ?: break
                    }
                }
            assertEquals("bad response: the reply is longer than $LINE bytes", error.message)
            assertEquals(1, closes, "the body is closed once")
            assertEquals(true, cancelledAtClose, "the call is cancelled before its body is closed")
        }

    @Test
    fun `a reply read through keeps its connection for reuse, one still being read past its limits does not`() =
        runBlocking {
            val transport = HttpTransport(keeping, io, LIMITS)
            server.enqueue(MockResponse.Builder().body("ok").build())
            assertEquals("ok", transport.send(request(), Redactor.SHAPES_ONLY) { it.maskedText() })
            assertEquals(1, keeping.connectionPool.idleConnectionCount(), "the connection is kept for reuse")
            // Twice the reply limit: what is left after the limit would be read on a plain close.
            server.enqueue(MockResponse.Builder().body(": ping\n".repeat(2 * LINE / PING)).build())
            assertThrows<ModelError.BadResponse> {
                transport.send(request(), Redactor.SHAPES_ONLY) { reply -> while (true) reply.lines() ?: break }
            }
            assertEquals(0, keeping.connectionPool.connectionCount(), "the cancelled call's connection is not kept")
        }

    @Test
    fun `a fixed-length reply that the read past the reply limit finishes still fails as too long`() =
        runBlocking {
            // Comment lines up to the limit, then one line past it: the last read takes the body to its end.
            val line = ":" + "p".repeat(COMMENT - 2) + "\n"
            val past = ":" + "p".repeat(PAST - 2) + "\n"
            server.enqueue(MockResponse.Builder().body(line.repeat(LINE / COMMENT) + past).build())
            val error =
                assertThrows<ModelError.BadResponse> {
                    HttpTransport(keeping, io, LIMITS).send(request(), Redactor.SHAPES_ONLY) { reply ->
                        while (true) reply.lines() ?: break
                    }
                }
            assertEquals("bad response: the reply is longer than $LINE bytes", error.message)
        }

    /** A dispatcher whose tasks run only when the test says so. */
    private class QueueDispatcher : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.put(block)
        }

        /** Waits for the next task without running it. */
        fun next(): Runnable = checkNotNull(tasks.poll(WAIT_S, TimeUnit.SECONDS)) { "nothing was dispatched" }

        fun runNext() = next().run()

        fun runUntilIdle() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    private class Events : EventListener() {
        @Volatile var canceled = false

        @Volatile var released = false

        override fun canceled(call: Call) {
            canceled = true
        }

        override fun connectionReleased(
            call: Call,
            connection: Connection,
        ) {
            released = true
        }
    }

    private companion object {
        const val WAIT_S = 5L

        /** The shortest line limit; [LIMITS] makes it the reply limit too. */
        const val LINE = 64 * 1024
        val LIMITS = AnthropicReplyLimits(LINE.toLong(), LINE.toLong())

        /** What OkHttp hands out per read of a body, at most. */
        const val SEGMENT = 8192L

        /** The bytes of `: ping` and its line end. */
        const val PING = 7

        /** The bytes of a comment line, and how far past the reply limit a body that ends past it goes. */
        const val COMMENT = 1024
        const val PAST = 32

        /** A remote value an error must not quote. */
        const val ECHOED = "plain-placeholder-remote-value-0001"
    }
}
