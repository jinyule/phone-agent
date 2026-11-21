package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.anthropic.Kit.base
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * How much of a successful reply [HttpReply] reads ([AnthropicReplyLimits]): a line up to the line limit
 * and a body up to the reply limit pass, one byte more fails as a [ModelError.BadResponse] that
 * names the limit and discards what the attempt streamed, however the body is cut into reads and
 * whichever line end it uses. A line or a body that never ends fails within a read past the
 * limit. Over HTTP the failure comes after what the reply streamed before it, and the connection
 * is released. The limits are checked on construction.
 */
class AnthropicReplyLimitsTest {
    private val server = Kit.loopbackServer()

    @AfterEach
    fun closeServer() = server.close()

    /** A body that arrives in exactly these pieces, one per read. */
    private class Pieces(
        pieces: List<ByteString>,
    ) : Source {
        private val pending = ArrayDeque(pieces)

        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long {
            val next = pending.removeFirstOrNull() ?: return -1
            sink.write(next)
            return next.size.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
    }

    /**
     * A body that never ends: [piece] on every read, as OkHttp hands a body out (at most a
     * segment per read). Past [hardLimit] bytes it fails the test instead of reading on.
     */
    private class Endless(
        private val piece: ByteString,
        private val hardLimit: Long,
    ) : Source {
        var produced = 0L
            private set

        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long {
            if (produced >= hardLimit) throw AssertionError("read $produced bytes of an endless body")
            sink.write(piece)
            produced += piece.size
            return piece.size.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() = Unit
    }

    @Suppress("InjectDispatcher") // The sources never block; the reply needs some I/O dispatcher.
    private fun reply(
        source: Source,
        limits: AnthropicReplyLimits,
    ): HttpReply {
        val response =
            Response
                .Builder()
                .request(Request.Builder().url("http://127.0.0.1/").build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(source.buffer().asResponseBody())
                .build()
        return HttpReply(response, Dispatchers.IO, Redactor.SHAPES_ONLY, limits)
    }

    /** Every line of the body, up to its end. */
    private suspend fun HttpReply.all(): List<String> = buildList { while (true) addAll(lines() ?: break) }

    /** How a line ends; [NONE] is the last line of a body that ends without a line end. */
    enum class End(
        val text: String,
    ) {
        LF("\n"),
        CRLF("\r\n"),
        CR("\r"),
        NONE(""),
    }

    /** How the body is cut into reads. */
    enum class Cut {
        /** All of it in one read. */
        WHOLE,

        /** A byte per read. */
        BYTES,

        /** The line in one read, its line end in another, a CRLF's CR and LF apart. */
        AT_END,
    }

    private fun cut(
        body: String,
        lineBytes: Int,
        cut: Cut,
    ): List<ByteString> {
        val bytes = body.encodeUtf8()
        return when (cut) {
            Cut.WHOLE -> listOf(bytes)
            Cut.BYTES -> bytes.bytes()
            Cut.AT_END -> listOf(bytes.substring(0, lineBytes)) + bytes.substring(lineBytes).bytes()
        }
    }

    /** Each byte of this on its own. */
    private fun ByteString.bytes(): List<ByteString> = List(size) { substring(it, it + 1) }

    /** A line of [lineBytes] bytes ended by [end], and a short line after it unless the body ends there. */
    private fun lineBody(
        lineBytes: Int,
        end: End,
    ): String = "x".repeat(lineBytes) + end.text + if (end == End.NONE) "" else "data: {}\n"

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("lineCases")
    fun `a line as long as the line limit is read`(
        end: End,
        cut: Cut,
    ) = runTest {
        val reply = reply(Pieces(cut(lineBody(LINE, end), LINE, cut)), SMALL)
        val expected = listOf("x".repeat(LINE)) + if (end == End.NONE) emptyList() else listOf("data: {}")
        assertEquals(expected, reply.all())
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("lineCases")
    fun `a line one byte longer than the line limit fails`(
        end: End,
        cut: Cut,
    ) = runTest {
        val reply = reply(Pieces(cut(lineBody(LINE + 1, end), LINE + 1, cut)), SMALL)
        assertTooLong(LINE_TOO_LONG, "$end, $cut") { reply.all() }
    }

    @Test
    fun `a line one byte longer than the default line limit fails`() =
        runTest {
            val line = AnthropicReplyLimits().maxLineBytes.toInt()
            val reply = reply(Pieces(listOf(lineBody(line + 1, End.LF).encodeUtf8())), AnthropicReplyLimits())
            assertTooLong("bad response: a line of the reply is longer than $line bytes", "default") { reply.all() }
        }

    @Test
    fun `a line that never ends fails within a read past the line limit`() =
        runTest {
            val endless = Endless("x".repeat(SEGMENT).encodeUtf8(), hardLimit = 4L * LINE)
            val reply = reply(endless, SMALL)
            assertTooLong(LINE_TOO_LONG, "endless line") { reply.all() }
            assertTrue(endless.produced <= LINE + SEGMENT, "read ${endless.produced} bytes")
        }

    /** A body of exactly [size] bytes in short lines ended by [end]. */
    private fun shortLines(
        size: Int,
        end: End,
    ): String {
        val ping = ": ping" + end.text
        val body =
            buildString {
                while (length + ping.length <= size) append(ping)
                if (length < size) append("\n".padStart(size - length, ':'))
            }
        check(body.encodeUtf8().size == size) { "built ${body.length} bytes, not $size" }
        return body
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("bodyCases")
    fun `a body as long as the reply limit is read`(
        end: End,
        cut: Cut,
    ) = runTest {
        val body = shortLines(REPLY, end)
        val lines = reply(Pieces(cut(body, 0, cut)), SMALL).all()
        assertEquals(body.lines().dropLast(1), lines)
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("bodyCases")
    fun `a body one byte longer than the reply limit fails`(
        end: End,
        cut: Cut,
    ) = runTest {
        val reply = reply(Pieces(cut(shortLines(REPLY + 1, end), 0, cut)), SMALL)
        assertTooLong(REPLY_TOO_LONG, "$end, $cut") { reply.all() }
    }

    @Test
    fun `a body that never ends fails within a read past the reply limit`() =
        runTest {
            val endless = Endless(": ping\n".repeat(SEGMENT / PING).encodeUtf8(), hardLimit = 4L * REPLY)
            val reply = reply(endless, SMALL)
            assertTooLong(REPLY_TOO_LONG, "endless body") { reply.all() }
            assertTrue(endless.produced <= REPLY + SEGMENT, "read ${endless.produced} bytes")
        }

    @Test
    fun `a whole JSON reply on one line past the line limit fails`() =
        runTest {
            val compact = "{\"x\":\"" + "y".repeat(LINE) + "\"}"
            val reply = reply(Pieces(listOf(compact.encodeUtf8())), SMALL)
            assertTooLong(LINE_TOO_LONG, "compact") { reply.readEvents({ false }, {}) }
        }

    @Test
    fun `a whole JSON reply in short lines past the reply limit fails`() =
        runTest {
            val pretty = "{\n" + "  \"x\": 1,\n".repeat(REPLY / PRETTY_LINE) + "  \"y\": 2\n}\n"
            val reply = reply(Pieces(listOf(pretty.encodeUtf8())), SMALL)
            assertTooLong(REPLY_TOO_LONG, "pretty") { reply.readEvents({ false }, {}) }
        }

    /** Connections of [client]'s pool that a call still holds. */
    private fun inUse(client: OkHttpClient) =
        client.connectionPool.connectionCount() - client.connectionPool.idleConnectionCount()

    /**
     * Sends a request with [SMALL] limits, answered with [body]; expects [message], [shown]
     * streamed before it, and the connection released.
     */
    private suspend fun assertStreamFails(
        body: String,
        message: String,
        shown: List<Delta>,
    ) {
        val client = AnthropicTimeouts().client()
        server.enqueueSse(body)
        val model =
            Kit
                .adapters(Keys(), client, SMALL)
                .model(Kit.profile(server.base()), Kit.MODEL, Kit.CAPABILITIES, Kit.blobs())
        val deltas = Deltas()
        assertTooLong(message, "stream") { model.complete(Kit.request(), deltas) }
        assertEquals(shown, deltas.all, "streamed before the failure")
        assertEquals(0, inUse(client), "the connection is released")
    }

    @Test
    fun `a stream with a line past the line limit fails after what it streamed`() =
        runTest {
            val long = "event: content_block_delta\ndata: {\"x\":\"" + "y".repeat(LINE) + "\"}\n\n"
            assertStreamFails(HI + long, LINE_TOO_LONG, listOf(Delta.Text("Hi")))
        }

    @Test
    fun `a stream past the reply limit fails after what it streamed`() =
        runTest {
            val pings = ": ping\n".repeat(REPLY / PING)
            assertStreamFails(HI + pings, REPLY_TOO_LONG, listOf(Delta.Text("Hi")))
        }

    @Test
    fun `adapters built as the app builds them read with the limits they are given`() =
        runTest {
            server.enqueueSse(HI + "data: " + "x".repeat(LINE) + "\n\n")
            val adapters = AnthropicAdapters(Keys(), limits = SMALL)
            val model = adapters.model(Kit.profile(server.base()), Kit.MODEL, Kit.CAPABILITIES, Kit.blobs())
            assertTooLong(LINE_TOO_LONG, "public constructor") { model.complete(Kit.request()) }
        }

    @Test
    fun `the defaults are 16 MiB a line and 32 MiB a reply`() {
        assertEquals(AnthropicReplyLimits(16L * 1024 * 1024, 32L * 1024 * 1024), AnthropicReplyLimits())
    }

    @Test
    fun `limits at their bounds are accepted`() {
        assertAll(
            { AnthropicReplyLimits(LINE.toLong(), LINE.toLong()) },
            { AnthropicReplyLimits(Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong()) },
            { AnthropicReplyLimits(LINE.toLong(), Long.MAX_VALUE) },
        )
    }

    @Test
    fun `limits past their bounds are refused`() {
        val refused =
            listOf(
                LINE - 1L to LINE - 1L,
                Int.MAX_VALUE + 1L to Int.MAX_VALUE + 1L,
                LINE + 1L to LINE.toLong(),
            )
        assertAll(
            refused.map { (line, reply) ->
                { assertThrows<IllegalArgumentException>("$line, $reply") { AnthropicReplyLimits(line, reply) } }
            },
        )
    }

    private suspend fun assertTooLong(
        message: String,
        case: String,
        read: suspend () -> Unit,
    ) {
        // Any type: an AssertionError means an endless body was read past its hard limit.
        val error = assertThrows<Throwable>(case) { read() }
        assertTrue(error is ModelError.BadResponse, "$case: $error")
        assertEquals(message, error.message, case)
        assertTrue((error as ModelError).discardsStreamed, "$case: what was streamed is discarded")
    }

    companion object {
        @JvmStatic
        fun lineCases(): List<Arguments> = End.entries.flatMap { end -> Cut.entries.map { Arguments.of(end, it) } }

        @JvmStatic
        fun bodyCases(): List<Arguments> =
            listOf(End.LF, End.CRLF).flatMap { end -> listOf(Cut.WHOLE, Cut.BYTES).map { Arguments.of(end, it) } }

        /** The shortest line limit. */
        const val LINE = 64 * 1024
        const val REPLY = 2 * LINE
        val SMALL = AnthropicReplyLimits(LINE.toLong(), REPLY.toLong())
        const val LINE_TOO_LONG = "bad response: a line of the reply is longer than $LINE bytes"
        const val REPLY_TOO_LONG = "bad response: the reply is longer than $REPLY bytes"

        /** What OkHttp hands out per read of a body, at most. */
        const val SEGMENT = 8192
        const val PING = 7
        const val PRETTY_LINE = 10

        /** The start of a reply: its message, a text block and `Hi` in it. */
        val HI: String =
            Kit.sse(
                "message_start" to
                    """{"type":"message_start","message":{"id":"msg_1","model":"claude-opus-5-5","content":[]}}""",
                "content_block_start" to
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                "content_block_delta" to
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
            )
    }
}
