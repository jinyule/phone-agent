package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.openai.unprobed
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.TimeSource
import dev.phoneagent.core.model.anthropic.Kit as ClaudeKit
import dev.phoneagent.core.model.openai.Kit as OpenAiKit

/**
 * The total deadline of a model request ([completeWithin]) cuts off the real adapters' HTTP
 * transport on a stream that only keeps alive (SSE comment lines, no data, so the read timeout
 * never fires): the request ends as the deadline's network error soon after it, and the server sees
 * its connection closed. Each adapter is tried with comments every [KEEP_ALIVE_MS], so that a read
 * returns soon after the deadline anyway, and with one comment followed by [SILENCE_MS] of nothing,
 * so that only cancelling the HTTP call ends the read blocked at the deadline. Real time and real
 * sockets; the test's own limit and the server's lifetime both lie well past the deadline, so a
 * request that is not cut off in time fails an assertion.
 */
class RequestDeadlineTransportTest {
    private val servers = mutableListOf<KeepAliveServer>()

    @AfterEach
    fun closeServers() = servers.forEach(KeepAliveServer::close)

    private fun server(intervalMs: Long): KeepAliveServer = KeepAliveServer(intervalMs).also(servers::add)

    private fun openAi(server: KeepAliveServer): Pair<ChatModel, ChatRequest> {
        val model =
            OpenAiKit
                .adapters()
                .unprobed(
                    OpenAiKit.profile("${server.base}/v1"),
                    OpenAiKit.MODEL,
                    OpenAiKit.capabilities(),
                    OpenAiKit.blobs(),
                )
        return model to with(OpenAiKit) { model.prepared(request()) }
    }

    private fun anthropic(server: KeepAliveServer): Pair<ChatModel, ChatRequest> =
        ClaudeKit
            .adapters()
            .model(ClaudeKit.profile(server.base), ClaudeKit.MODEL, ClaudeKit.CAPABILITIES, ClaudeKit.blobs()) to
            ClaudeKit.request()

    private fun cutOff(
        server: KeepAliveServer,
        call: Pair<ChatModel, ChatRequest>,
    ) = runBlocking {
        val (model, request) = call
        val start = TimeSource.Monotonic.markNow()
        val outcome =
            withTimeoutOrNull(TEST_LIMIT_MS) {
                try {
                    model.completeWithin(DEADLINE_MS, request) {}
                } catch (failed: ModelError) {
                    failed
                }
            }
        val took = start.elapsedNow().inWholeMilliseconds
        assertNotNull(outcome, "the request was not cut off within $TEST_LIMIT_MS ms")
        assertEquals("network: model request passed its $DEADLINE_MS ms deadline", (outcome as ModelError).message)
        assertTrue(took in DEADLINE_MS..DEADLINE_MS + SLACK_MS, "ended after $took ms")
        assertTrue(server.kept(), "the server never streamed keep-alives")
        assertTrue(server.closed.await(SLACK_MS, TimeUnit.MILLISECONDS), "the server did not see the connection closed")
    }

    @Test
    fun `an OpenAI-compatible stream that only keeps alive is cut off at the deadline`() {
        val server = server(KEEP_ALIVE_MS)
        cutOff(server, openAi(server))
    }

    @Test
    fun `an OpenAI-compatible read blocked at the deadline is cut off then`() {
        val server = server(SILENCE_MS)
        cutOff(server, openAi(server))
    }

    @Test
    fun `an Anthropic stream that only keeps alive is cut off at the deadline`() {
        val server = server(KEEP_ALIVE_MS)
        cutOff(server, anthropic(server))
    }

    @Test
    fun `an Anthropic read blocked at the deadline is cut off then`() {
        val server = server(SILENCE_MS)
        cutOff(server, anthropic(server))
    }

    /**
     * Answers the first connection with a `200` event stream that sends only an SSE comment every
     * [intervalMs] and never ends; [closed] opens once the client closes the connection (the read
     * sees its end, or a write fails). Closes itself after [LIFETIME_MS] whatever happens.
     */
    private class KeepAliveServer(
        private val intervalMs: Long,
    ) : AutoCloseable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val alive = CountDownLatch(1)
        private val sent = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val base = "http://127.0.0.1:${listener.localPort}"

        init {
            thread(name = "keep-alive-server", isDaemon = true) { serve() }
        }

        fun kept(): Boolean = sent.count == 0L

        private fun serve() {
            val socket =
                try {
                    listener.accept()
                } catch (expectedClose: IOException) {
                    // close() ended the wait: the test is over.
                    return
                }
            socket.use {
                thread(name = "keep-alive-reader", isDaemon = true) { readToEnd(socket) }
                stream(socket)
            }
        }

        /** Reads the request and whatever follows until the client closes its side. */
        private fun readToEnd(socket: Socket) {
            val buffer = ByteArray(BUFFER_BYTES)
            try {
                while (socket.getInputStream().read(buffer) >= 0) {
                    // The request is not looked at; only its end matters.
                }
                closed.countDown()
            } catch (expectedReset: IOException) {
                // A reset by the client is a close too; one by this server's own close is after the test.
                closed.countDown()
            }
        }

        private fun stream(socket: Socket) {
            val out = socket.getOutputStream()
            val comment = ": keep-alive\n\n".toByteArray()
            val chunk = "${Integer.toHexString(comment.size)}\r\n".toByteArray() + comment + "\r\n".toByteArray()
            val until = TimeSource.Monotonic.markNow()
            try {
                out.write(HEAD.toByteArray())
                while (until.elapsedNow().inWholeMilliseconds < LIFETIME_MS) {
                    out.write(chunk)
                    out.flush()
                    sent.countDown()
                    if (alive.await(intervalMs, TimeUnit.MILLISECONDS)) return
                }
            } catch (expectedClose: IOException) {
                // The client closed the connection: a write after that fails.
                closed.countDown()
            }
        }

        override fun close() {
            alive.countDown()
            listener.close()
        }
    }

    private companion object {
        const val DEADLINE_MS = 500L
        const val SLACK_MS = 2_000L
        const val TEST_LIMIT_MS = 5_000L
        const val LIFETIME_MS = 10_000L
        const val KEEP_ALIVE_MS = 50L

        /** Past the deadline plus [SLACK_MS]: a read that only the next comment ends returns too late. */
        const val SILENCE_MS = 4_000L
        const val BUFFER_BYTES = 4_096
        const val HEAD =
            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
    }
}
