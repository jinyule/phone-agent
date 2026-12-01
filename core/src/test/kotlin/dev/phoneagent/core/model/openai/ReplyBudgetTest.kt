package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * How a reply that goes past its limits ([ReplyLimits]) ends. The `data:` lines of one event share
 * the reply limit, with no limit of their own, and the bytes buffered before the first read for
 * lines count toward it. The lines that end within the reply limit are handed out before the reply
 * fails, however the body is cut into reads, and no byte past it is parsed: an event that ends
 * within it is dispatched, a terminal one ends the reply, and arguments it showed are checked for
 * an echoed key before the reply fails as too long. A line past the line limit fails the same way,
 * after the lines before it, and a reply past both limits fails on the one it passes first.
 * Arguments that show the key only once leniently decoded are previewed as sent before the echo
 * fails the reply; arguments that show it as sent are not previewed.
 */
class ReplyBudgetTest {
    /** A body that arrives in exactly these pieces, one per read, whatever the read asks for. */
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

    /** A body that hands out [pieces] in order, at most what each read asks for; counts and records its close. */
    private class Feed(
        pieces: List<String>,
    ) : Source {
        private val pending = ArrayDeque(pieces.map { Buffer().writeUtf8(it) })
        var read = 0L
            private set
        var closed = false
            private set

        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long {
            check(!closed) { "read after close" }
            val next = pending.firstOrNull() ?: return -1
            val count = minOf(next.size, byteCount)
            sink.write(next, count)
            if (next.exhausted()) pending.removeFirst()
            read += count
            return count
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            closed = true
        }
    }

    /** How the body is cut into reads. */
    enum class Cut {
        /** All of it in one read. */
        WHOLE,

        /** A byte per read. */
        BYTES,
    }

    private fun pieces(
        body: String,
        cut: Cut,
    ): Source {
        val bytes = body.encodeUtf8()
        return when (cut) {
            Cut.WHOLE -> Pieces(listOf(bytes))
            Cut.BYTES -> Pieces(List(bytes.size) { bytes.substring(it, it + 1) })
        }
    }

    @Suppress("InjectDispatcher") // The sources never block; the reply needs some I/O dispatcher.
    private fun reply(
        source: BufferedSource,
        limits: ReplyLimits,
    ): HttpReply = HttpReply(response(request(), source), Dispatchers.IO, Redactor.SHAPES_ONLY, limits)

    private fun reply(
        source: Source,
        limits: ReplyLimits,
    ): HttpReply = reply(source.buffer(), limits)

    /** Reads the reply's events, their data into [events], each one ending it when [terminal]; JSON fails. */
    private suspend fun HttpReply.readInto(
        events: MutableList<String>,
        terminal: Boolean = false,
    ) = readEvents({ event -> terminal.also { events += event.data } }, { fail("not JSON") })

    /** The lines handed out before the reply failed, and how it failed. */
    private suspend fun HttpReply.untilFailure(): Pair<List<String>, ModelError> {
        val lines = mutableListOf<String>()
        while (true) {
            try {
                lines += lines() ?: fail("the body ended without a failure; lines: ${lines.size}")
            } catch (failure: ModelError) {
                return lines to failure
            }
        }
    }

    /** The message [read] failed with, or `null` when it finished. */
    private suspend fun failureOf(read: suspend () -> Unit): String? =
        try {
            read()
            null
        } catch (failure: ModelError) {
            failure.message
        }

    /** Where the reply limit falls in a body made of [before] bytes of comments, then [rest]. */
    enum class Edge(
        val before: Int,
        val rest: String,
        val handedOut: List<String>,
    ) {
        /** A line ends on the last byte within the limit. */
        LF_ON_LAST(LINE - 3, "ab\ncd\n", listOf("ab")),

        /** A line ends on the first byte past the limit. */
        LF_PAST(LINE - 2, "ab\ncd\n", emptyList()),

        /** A CR on the last byte within the limit ends its line; the LF past it is not read as a line. */
        CR_ON_LAST(LINE - 3, "ab\r\ncd\n", listOf("ab")),
    }

    @Test
    fun `the lines that end within the reply limit are handed out before the reply fails, however it is cut`() =
        runTest {
            // Every cell is read before any is checked, so a failure reports them all.
            val cells =
                Edge.entries.flatMap { edge ->
                    Cut.entries.map { cut ->
                        val body = pieces(comments(edge.before) + edge.rest, cut)
                        Triple(edge, cut, reply(body, TIGHT).untilFailure())
                    }
                }
            assertAll(
                cells.flatMap { (edge, cut, outcome) ->
                    val (lines, failure) = outcome
                    listOf(
                        { assertEquals(REPLY_TOO_LONG, failure.message, "$edge, $cut") },
                        { assertEquals(commentLines(edge.before) + edge.handedOut, lines, "$edge, $cut: lines") },
                    )
                },
            )
        }

    /** Where a line that passes the line limit starts, after comments, and the limit the reply fails on. */
    enum class Overlap(
        val before: Int,
        val failure: String,
    ) {
        /** It passes the line limit at a byte within the reply limit. */
        LINE_FIRST(LINE - 200, "bad response: a line of the reply is longer than $LINE bytes"),

        /** The body passes the reply limit before the line passes the line limit. */
        REPLY_FIRST(LINE + 100, "bad response: the reply is longer than ${2 * LINE} bytes"),
    }

    @Test
    fun `a reply past both limits fails on the one it passes first, however it is cut`() =
        runTest {
            val cells =
                Overlap.entries.flatMap { overlap ->
                    val body = comments(overlap.before) + "x".repeat(LINE + 300)
                    Cut.entries.map { cut -> Triple(overlap, cut, reply(pieces(body, cut), SMALL).untilFailure()) }
                }
            assertAll(
                cells.flatMap { (overlap, cut, outcome) ->
                    val (lines, failure) = outcome
                    listOf(
                        { assertEquals(overlap.failure, failure.message, "$overlap, $cut") },
                        { assertEquals(commentLines(overlap.before), lines, "$overlap, $cut: lines") },
                    )
                },
            )
        }

    @ParameterizedTest
    @EnumSource(Cut::class)
    fun `an event that ends within the reply limit is dispatched and no byte past it is parsed`(cut: Cut) =
        runTest {
            val events = mutableListOf<String>()
            val within = comments(LINE - EVENT) + "data: a\n\n" + "data: b\n\n"
            val error =
                assertThrows<ModelError.BadResponse> {
                    reply(pieces(within, cut), TIGHT).readInto(events)
                }
            assertEquals(REPLY_TOO_LONG, error.message)
            assertEquals(listOf("a"), events, "dispatched before the failure")
        }

    @ParameterizedTest
    @EnumSource(Cut::class)
    fun `an event whose closing blank line is past the reply limit is not dispatched`(cut: Cut) =
        runTest {
            val events = mutableListOf<String>()
            val past = comments(LINE - EVENT + 1) + "data: a\n\n"
            val error =
                assertThrows<ModelError.BadResponse> {
                    reply(pieces(past, cut), TIGHT).readInto(events)
                }
            assertEquals(REPLY_TOO_LONG, error.message)
            assertEquals(emptyList<String>(), events)
        }

    @ParameterizedTest
    @EnumSource(Cut::class)
    fun `a terminal event that ends within the reply limit ends the reply, whatever follows it`(cut: Cut) =
        runTest {
            val events = mutableListOf<String>()
            val body = comments(LINE - EVENT) + "data: a\n\n" + "data: b\n\n"
            val failure = failureOf { reply(pieces(body, cut), TIGHT).readInto(events, terminal = true) }
            assertEquals(null, failure, "the reply ends at its terminal event")
            assertEquals(listOf("a"), events)
        }

    @Test
    fun `the lines before a line past the line limit are handed out first, even from the same read`() =
        runTest {
            val body = "data: a\n\n" + "x".repeat(LINE + 1) + "\n"
            val events = mutableListOf<String>()
            val error =
                assertThrows<ModelError.BadResponse> {
                    reply(pieces(body, Cut.WHOLE), SMALL).readInto(events)
                }
            assertEquals(LINE_TOO_LONG, error.message)
            assertEquals(listOf("a"), events)
        }

    /** How the event that shows the key arrives: apart from what follows it, or in the same read. */
    enum class Arrival { APART, TOGETHER }

    /** The protocol of a cell and how the bytes past the limit arrive. */
    enum class Cell(
        val protocol: ModelProtocol,
        val arrival: Arrival,
    ) {
        CHAT_APART(ModelProtocol.OPENAI_CHAT_COMPLETIONS, Arrival.APART),
        CHAT_TOGETHER(ModelProtocol.OPENAI_CHAT_COMPLETIONS, Arrival.TOGETHER),
        RESPONSES_APART(ModelProtocol.OPENAI_RESPONSES, Arrival.APART),
        RESPONSES_TOGETHER(ModelProtocol.OPENAI_RESPONSES, Arrival.TOGETHER),
    }

    /** What a reply failed with, what it streamed, and whether its body was read and closed. */
    private class Outcome(
        val error: Throwable,
        val deltas: List<Delta>,
        val read: Long,
        val closed: Boolean,
    )

    /** A reply on [cell] whose events show [args] and end [ECHO_END_BEFORE_LIMIT] bytes before the limit. */
    private suspend fun exchange(
        cell: Cell,
        args: String,
    ): Outcome {
        val echo = echo(cell.protocol, args)
        val before = comments(LINE - ECHO_END_BEFORE_LIMIT - echo.length).chunked(PIECE)
        val after = comments(TAIL)
        val feed = Feed(if (cell.arrival == Arrival.APART) before + echo + after else before + (echo + after))
        val client = OkHttpClient.Builder().addInterceptor { chain -> response(chain.request(), feed.buffer()) }.build()
        val model =
            Kit
                .adapters(Keys(KEY), client, TIGHT)
                .unprobed(Kit.profile(BASE, cell.protocol), Kit.MODEL, Kit.capabilities(), Kit.blobs())
        val deltas = Deltas()
        // Any type: a failure message must not print an error before it is checked.
        val error = assertThrows<Throwable> { model.send(Kit.request(), deltas) }
        return Outcome(error, deltas.all.toList(), feed.read, feed.closed)
    }

    /** Fails unless [outcome] is the echo's fixed failure, with the body closed. */
    private fun assertEcho(outcome: Outcome) {
        val error = outcome.error
        val texts = generateSequence(error) { it.cause }.map { it.toString() } + error.stackTraceToString()
        assertFalse(texts.any { KEY in it || ESCAPED_KEY in it }, "the error or a cause shows the key (not printed)")
        assertTrue(error is ModelError.BadResponse, error.javaClass.name)
        assertEquals("bad response: ${CredentialEcho.DETAIL}", error.message)
        assertTrue((error as ModelError).discardsStreamed, "what was shown is taken back")
        assertTrue(outcome.closed, "the body is closed")
    }

    private fun callId(protocol: ModelProtocol) =
        ToolCallId(if (protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS) "call_1" else "c1")

    @ParameterizedTest
    @EnumSource(Cell::class)
    fun `arguments that show the key only once leniently decoded are previewed as sent, then fail as the echo`(
        cell: Cell,
    ) = runTest {
        val outcome = exchange(cell, ARGS)
        assertEcho(outcome)
        val id = callId(cell.protocol)
        val shown = listOf(Delta.ToolCallStarted(id, "get_weather"), Delta.ToolCallArgs(id, ARGS))
        assertEquals(shown, outcome.deltas, "shown as sent, however the bytes past the limit arrive")
        assertEquals(LINE + TAIL - ECHO_END_BEFORE_LIMIT.toLong(), outcome.read, "read to the bytes past the limit")
    }

    @ParameterizedTest
    @EnumSource(Cell::class)
    fun `arguments that show the key as sent fail as the echo before they are previewed`(cell: Cell) =
        runTest {
            val outcome = exchange(cell, AS_SENT_ARGS)
            assertEcho(outcome)
            val calls = outcome.deltas.filter { it is Delta.ToolCallStarted || it is Delta.ToolCallArgs }
            assertEquals(listOf(Delta.ToolCallStarted(callId(cell.protocol), "get_weather")), calls)
        }

    @Test
    fun `the data lines of one event share the reply limit`() =
        runTest {
            val half = "x".repeat(DATA_LINE)
            val event = "data: $half\ndata: $half\n\n"
            val events = mutableListOf<String>()
            val failure = failureOf { reply(Feed(event.chunked(SEGMENT)), SMALL).readInto(events) }
            assertEquals(null, failure, "within a reply limit of two lines")
            assertEquals(listOf("$half\n$half"), events, "dispatched within a reply limit of two lines")
            val error =
                assertThrows<ModelError.BadResponse> {
                    reply(Feed(event.chunked(SEGMENT)), TIGHT).readEvents({ fail("dispatched") }, { fail("not JSON") })
                }
            assertEquals(REPLY_TOO_LONG, error.message)
        }

    @Test
    fun `bytes buffered before the first read for lines count toward the reply limit`() =
        runTest {
            val over = Feed(comments(LINE + PAST).chunked(PIECE)).buffer()
            assertTrue(over.request(PREREAD), "the source reads ahead")
            assertTrue(over.buffer.size > PREREAD, "more than asked for is buffered")
            val error = assertThrows<ModelError.BadResponse> { reply(over, TIGHT).readEvents({ false }, {}) }
            assertEquals(REPLY_TOO_LONG, error.message)
            val exact = Feed(comments(LINE).chunked(PIECE)).buffer()
            assertTrue(exact.request(PREREAD), "the source reads ahead")
            val failure = failureOf { reply(exact, TIGHT).readEvents({ false }, { fail("not JSON") }) }
            assertEquals(null, failure, "exactly the limit")
        }

    private companion object {
        /** The shortest line limit; [TIGHT] makes it the reply limit too. */
        const val LINE = 64 * 1024
        val TIGHT = ReplyLimits(LINE.toLong(), LINE.toLong())
        val SMALL = ReplyLimits(LINE.toLong(), 2L * LINE)
        const val LINE_TOO_LONG = "bad response: a line of the reply is longer than $LINE bytes"
        const val REPLY_TOO_LONG = "bad response: the reply is longer than $LINE bytes"

        /** The bytes of `data: a` and its blank line. */
        const val EVENT = 9

        /** One of two `data:` lines that together pass [LINE] but not [SMALL]'s reply limit. */
        const val DATA_LINE = 40 * 1024

        /** What OkHttp hands out per read of a body, at most. */
        const val SEGMENT = 8192
        const val PIECE = 4096

        /** What is asked of the body before lines are read, and how far past the limit it goes. */
        const val PREREAD = 512L
        const val PAST = 128

        /** The event that shows the key ends this many bytes before the limit; [TAIL] bytes of comments follow it. */
        const val ECHO_END_BEFORE_LIMIT = 64
        const val TAIL = 96
        const val COMMENT = 1024
        const val BASE = "http://127.0.0.1/v1"

        /** A key of no known shape, and its spelling with the first letter as a `\u` escape. */
        const val KEY = "plain-placeholder-budget-0003"
        val ESCAPED_KEY = "~u0070lain-placeholder-budget-0003".replace('~', Char(BACKSLASH))
        const val BACKSLASH = 92

        /** Arguments that show [KEY] only once leniently decoded, and arguments that show it as sent. */
        val ARGS = """{"city":"$ESCAPED_KEY"}"""
        const val AS_SENT_ARGS = """{"city":"$KEY"}"""

        fun request(): Request = Request.Builder().url("$BASE/x").build()

        fun response(
            request: Request,
            source: BufferedSource,
        ): Response =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(source.asResponseBody())
                .build()

        /** Comment lines of [bytes] bytes in all, each ended by LF. */
        fun comments(bytes: Int): String =
            buildString {
                val line = ":" + "p".repeat(COMMENT - 2) + "\n"
                repeat(bytes / COMMENT) { append(line) }
                if (bytes % COMMENT > 0) append("\n".padStart(bytes % COMMENT, ':'))
            }

        /** The lines of [comments] of [bytes] bytes, without their ends. */
        fun commentLines(bytes: Int): List<String> = comments(bytes).split('\n').dropLast(1)

        /** The events that start call `get_weather` on [protocol] and show [arguments] in one delta. */
        fun echo(
            protocol: ModelProtocol,
            arguments: String,
        ): String {
            val args = JsonPrimitive(arguments)
            return if (protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS) {
                Kit.sse(
                    """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1",""" +
                        """"function":{"name":"get_weather","arguments":$args}}]}}]}""",
                    done = false,
                )
            } else {
                Kit.sse(
                    """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call",""" +
                        """"id":"fc_1","call_id":"c1","name":"get_weather","arguments":""}}""",
                    """{"type":"response.function_call_arguments.delta","item_id":"fc_1",""" +
                        """"output_index":0,"delta":$args}""",
                    done = false,
                )
            }
        }
    }
}
