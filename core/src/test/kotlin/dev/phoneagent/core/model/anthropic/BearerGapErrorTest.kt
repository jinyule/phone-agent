package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.anthropic.Kit.enqueueError
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * A token after a format or control character, or in quotes, as a provider's error shows it:
 * `Bearer`, then a format or control character or a quote, then a token this request did not send
 * (model-layer §2 rule 4); and a token after a run of bearer words whose last word ends in a format
 * character, quoted or not. In a message field, an error object without one (written back, its
 * escapes escaped again), each of those in a stream's error event, an error body longer than the
 * read (cut, so quoted as written, its quotes escaped), an error page that is not JSON, and a
 * redirect target: the test server's addHeader refuses characters other than printable ASCII, so
 * the target is added with addHeaderLenient, as a server may send it. The token is masked; the
 * words around it stay. And a message whose escapes, as a JSON writer writes them by default, put
 * an escape where masking text as written takes it for the token or hide the gap before the token
 * ([Escaped]): a cut body is withheld, every other place masks the token in place.
 */
class BearerGapErrorTest {
    private val server = Kit.loopbackServer()

    @AfterEach
    fun closeServer() = server.close()

    /** Where the provider's text goes. */
    enum class Place {
        MESSAGE,
        NO_MESSAGE,
        ERROR_PAGE,
        REDIRECT,
        STREAM_MESSAGE,
        STREAM_NO_MESSAGE,
        CUT_JSON,
    }

    /** How `Bearer` and the token are joined, and what is shown for them. */
    enum class Shape(
        val text: String,
        val masked: String,
    ) {
        MONGOLIAN_VOWEL_SEPARATOR("Bearer${point(0x180E)}$TOKEN", "Bearer${point(0x180E)}***"),
        ZERO_WIDTH_SPACE("Bearer${point(0x200B)}$TOKEN", "Bearer${point(0x200B)}***"),
        FILE_SEPARATOR("Bearer${point(0x001C)}$TOKEN", "Bearer${point(0x001C)}***"),
        QUOTED("Bearer \"$TOKEN\"", "Bearer ***\""),

        /** Quotes written as HTML entities, as a gateway's error page writes them. */
        HTML_QUOTED("Bearer &quot;$TOKEN&quot;", "Bearer ***&quot;"),

        /** The same, as numeric references with a leading zero, as PHP's default escaping writes `'`. */
        PADDED_HTML_QUOTED("Bearer &#039;$TOKEN&#039;", "Bearer ***&#039;"),

        /** A run of bearer words, the last ending in a format character: the token after it. */
        AFTER_A_RUN("Bearer Bearer${point(0x200B)} $TOKEN", "Bearer ***"),

        /** The same, the token quoted right after the format character. */
        QUOTED_AFTER_A_RUN("Bearer Bearer${point(0x200B)}\"$TOKEN\"", "Bearer ***\""),

        /** The same, the quote escaped with a backslash. */
        ESCAPED_QUOTE_AFTER_A_RUN("Bearer Bearer${point(0x200B)}$BS\"$TOKEN$BS\"", "Bearer ***\""),

        /** The same, the quotes written as HTML entities. */
        HTML_QUOTED_AFTER_A_RUN("Bearer Bearer${point(0x200B)}&quot;$TOKEN&quot;", "Bearer ***&quot;"),
    }

    /** One case: [shape] in [place]. */
    enum class Cell(
        val place: Place,
        val shape: Shape,
    ) {
        MESSAGE_MVS(Place.MESSAGE, Shape.MONGOLIAN_VOWEL_SEPARATOR),
        MESSAGE_ZWSP(Place.MESSAGE, Shape.ZERO_WIDTH_SPACE),
        MESSAGE_FS(Place.MESSAGE, Shape.FILE_SEPARATOR),
        MESSAGE_QUOTED_AFTER_A_RUN(Place.MESSAGE, Shape.QUOTED_AFTER_A_RUN),
        MESSAGE_QUOTED(Place.MESSAGE, Shape.QUOTED),
        MESSAGE_AFTER_A_RUN(Place.MESSAGE, Shape.AFTER_A_RUN),
        MESSAGE_HTML_QUOTED(Place.MESSAGE, Shape.HTML_QUOTED),
        NO_MESSAGE_MVS(Place.NO_MESSAGE, Shape.MONGOLIAN_VOWEL_SEPARATOR),
        NO_MESSAGE_ZWSP(Place.NO_MESSAGE, Shape.ZERO_WIDTH_SPACE),
        NO_MESSAGE_FS(Place.NO_MESSAGE, Shape.FILE_SEPARATOR),
        NO_MESSAGE_QUOTED_AFTER_A_RUN(Place.NO_MESSAGE, Shape.QUOTED_AFTER_A_RUN),
        NO_MESSAGE_QUOTED(Place.NO_MESSAGE, Shape.QUOTED),
        NO_MESSAGE_AFTER_A_RUN(Place.NO_MESSAGE, Shape.AFTER_A_RUN),
        ERROR_PAGE_MVS(Place.ERROR_PAGE, Shape.MONGOLIAN_VOWEL_SEPARATOR),
        ERROR_PAGE_ZWSP(Place.ERROR_PAGE, Shape.ZERO_WIDTH_SPACE),
        ERROR_PAGE_FS(Place.ERROR_PAGE, Shape.FILE_SEPARATOR),
        ERROR_PAGE_QUOTED_AFTER_A_RUN(Place.ERROR_PAGE, Shape.QUOTED_AFTER_A_RUN),
        ERROR_PAGE_QUOTED(Place.ERROR_PAGE, Shape.QUOTED),
        ERROR_PAGE_HTML_QUOTED(Place.ERROR_PAGE, Shape.HTML_QUOTED),
        REDIRECT_MVS(Place.REDIRECT, Shape.MONGOLIAN_VOWEL_SEPARATOR),
        REDIRECT_ZWSP(Place.REDIRECT, Shape.ZERO_WIDTH_SPACE),
        REDIRECT_FS(Place.REDIRECT, Shape.FILE_SEPARATOR),
        REDIRECT_QUOTED(Place.REDIRECT, Shape.QUOTED),
        REDIRECT_PADDED_HTML_QUOTED(Place.REDIRECT, Shape.PADDED_HTML_QUOTED),
        ERROR_PAGE_PADDED_HTML_QUOTED(Place.ERROR_PAGE, Shape.PADDED_HTML_QUOTED),
        MESSAGE_PADDED_HTML_QUOTED(Place.MESSAGE, Shape.PADDED_HTML_QUOTED),
        STREAM_MESSAGE_QUOTED_AFTER_A_RUN(Place.STREAM_MESSAGE, Shape.QUOTED_AFTER_A_RUN),
        STREAM_NO_MESSAGE_QUOTED_AFTER_A_RUN(Place.STREAM_NO_MESSAGE, Shape.QUOTED_AFTER_A_RUN),
        CUT_JSON_QUOTED_AFTER_A_RUN(Place.CUT_JSON, Shape.QUOTED_AFTER_A_RUN),
        MESSAGE_ESCAPED_QUOTE_AFTER_A_RUN(Place.MESSAGE, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        NO_MESSAGE_ESCAPED_QUOTE_AFTER_A_RUN(Place.NO_MESSAGE, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        ERROR_PAGE_ESCAPED_QUOTE_AFTER_A_RUN(Place.ERROR_PAGE, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        REDIRECT_ESCAPED_QUOTE_AFTER_A_RUN(Place.REDIRECT, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        STREAM_MESSAGE_ESCAPED_QUOTE_AFTER_A_RUN(Place.STREAM_MESSAGE, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        STREAM_NO_MESSAGE_ESCAPED_QUOTE_AFTER_A_RUN(Place.STREAM_NO_MESSAGE, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        CUT_JSON_ESCAPED_QUOTE_AFTER_A_RUN(Place.CUT_JSON, Shape.ESCAPED_QUOTE_AFTER_A_RUN),
        MESSAGE_HTML_QUOTED_AFTER_A_RUN(Place.MESSAGE, Shape.HTML_QUOTED_AFTER_A_RUN),
        NO_MESSAGE_HTML_QUOTED_AFTER_A_RUN(Place.NO_MESSAGE, Shape.HTML_QUOTED_AFTER_A_RUN),
        ERROR_PAGE_HTML_QUOTED_AFTER_A_RUN(Place.ERROR_PAGE, Shape.HTML_QUOTED_AFTER_A_RUN),
        REDIRECT_HTML_QUOTED_AFTER_A_RUN(Place.REDIRECT, Shape.HTML_QUOTED_AFTER_A_RUN),
        STREAM_MESSAGE_HTML_QUOTED_AFTER_A_RUN(Place.STREAM_MESSAGE, Shape.HTML_QUOTED_AFTER_A_RUN),
        STREAM_NO_MESSAGE_HTML_QUOTED_AFTER_A_RUN(Place.STREAM_NO_MESSAGE, Shape.HTML_QUOTED_AFTER_A_RUN),
        CUT_JSON_HTML_QUOTED_AFTER_A_RUN(Place.CUT_JSON, Shape.HTML_QUOTED_AFTER_A_RUN),
    }

    /** How a JSON writer escapes a string by default. */
    enum class Writer {
        /** kotlinx.serialization: control characters as escapes, every other character as it is. */
        KOTLINX,

        /** Go's encoding/json: `&`, `<` and `>` as escapes too. */
        GO,

        /** Python's json.dumps (ensure_ascii): every character past printable ASCII as an escape too. */
        PYTHON,
        ;

        /** [text] as a JSON string, quotes included. */
        fun write(text: String): String {
            val json = JsonPrimitive(text).toString()
            return when (this) {
                KOTLINX -> json
                GO -> json.replace("&", "${BS}u0026").replace("<", "${BS}u003c").replace(">", "${BS}u003e")
                PYTHON -> json.map { if (it.code > LAST_PRINTABLE) escaped(it) else "$it" }.joinToString("")
            }
        }
    }

    /**
     * A message whose escapes, as [writer] writes them, read as written put an escape where masking
     * takes it for the token, or hide the gap before the token; decoded, it shows as [masked].
     */
    enum class Escaped(
        val message: String,
        val writer: Writer,
        val masked: String,
    ) {
        HTML_QUOTED("upstream: Bearer &quot;$TOKEN&quot; rejected", Writer.GO, "upstream: Bearer ***&quot; rejected"),
        HTML_APOSTROPHES("upstream: Bearer &#39;$TOKEN&#39; rejected", Writer.GO, "upstream: Bearer ***&#39; rejected"),
        QUOTED_AFTER_A_RUN(
            "Bearer Bearer${point(0x200B)}\"$TOKEN\" rejected",
            Writer.PYTHON,
            "Bearer ***\" rejected",
        ),
        AFTER_A_RUN("Bearer Bearer${point(0x200B)} $TOKEN rejected", Writer.PYTHON, "Bearer *** rejected"),
        AFTER_A_WORD_ENDING_IN_BEARER(
            "Bearer forbearer${point(0xA0)} $TOKEN rejected",
            Writer.PYTHON,
            "Bearer *** rejected",
        ),
        LINE_FEED_BETWEEN_SPACES("Bearer \n $TOKEN rejected", Writer.KOTLINX, "Bearer \n *** rejected"),
        LINE_FEED_BEFORE_A_QUOTE("Bearer \n\"$TOKEN\" rejected", Writer.KOTLINX, "Bearer \n***\" rejected"),
        LINE_FEED_BEFORE_AN_HTML_QUOTE(
            "Bearer \n&quot;$TOKEN&quot; rejected",
            Writer.KOTLINX,
            "Bearer \n***&quot; rejected",
        ),
        CARRIAGE_RETURN_LINE_FEED("Bearer \r\n $TOKEN rejected", Writer.KOTLINX, "Bearer \r\n *** rejected"),
    }

    /** The error of a call answered with [text] in [place], written in JSON as [quoted]. */
    private suspend fun failure(
        place: Place,
        text: String,
        quoted: String = JsonPrimitive(text).toString(),
    ): ModelError {
        when (place) {
            Place.MESSAGE -> {
                server.enqueueError(
                    500,
                    """{"type":"error","error":{"type":"api_error","message":$quoted}}""",
                )
            }

            Place.NO_MESSAGE -> {
                server.enqueueError(
                    500,
                    """{"type":"error","error":{"type":"api_error","note":$quoted}}""",
                )
            }

            Place.ERROR_PAGE -> {
                server.enqueueError(502, "<html>$text</html>")
            }

            Place.REDIRECT -> {
                server.enqueue(redirect("https://proxy.example.com/v1?note=$text"))
            }

            Place.STREAM_MESSAGE -> {
                val event = """{"type":"error","error":{"type":"api_error","message":$quoted}}"""
                server.enqueueSse(Kit.sse("error" to event))
            }

            Place.STREAM_NO_MESSAGE -> {
                val event = """{"type":"error","error":{"type":"api_error","note":$quoted}}"""
                server.enqueueSse(Kit.sse("error" to event))
            }

            Place.CUT_JSON -> {
                server.enqueueError(
                    500,
                    """{"type":"error","error":{"type":"api_error","message":$quoted,"trace":"$TRACE"}}""",
                )
            }
        }
        return assertThrows<ModelError> { Kit.model(server).complete(Kit.request()) }
    }

    @ParameterizedTest
    @EnumSource(Cell::class)
    fun `a token after a format or control character or in quotes is masked`(cell: Cell) =
        runTest {
            val error = failure(cell.place, "upstream: " + cell.shape.text + " rejected")
            val printed = "${error.message}\n${error.stackTraceToString()}"
            assertFalse(
                TOKEN in printed || TOKEN in JsonEscapes.lenientDecode(printed),
                "$cell: the error shows the token",
            )
            val masked = "upstream: " + cell.shape.masked + " rejected"
            // An error object without a message is shown written back: its escapes escaped again.
            val writtenBack = cell.place == Place.NO_MESSAGE || cell.place == Place.STREAM_NO_MESSAGE
            val shown = if (writtenBack) JsonPrimitive(masked).toString().removeSurrounding("\"") else masked
            assertTrue(error.message.orEmpty().contains(shown), "$cell: ${error.message}")
        }

    /**
     * A scheme quoted with the space after it: the closing quote opens no token, so the note is shown
     * whole (as an error object without a message shows it: written back, its quotes escaped).
     */
    @ParameterizedTest
    @EnumSource(Place::class, names = ["MESSAGE", "NO_MESSAGE", "ERROR_PAGE"])
    fun `a quoted scheme with a space before its closing quote is shown whole`(place: Place) =
        runTest {
            val note = "scheme \"Bearer \" is not accepted"
            val error = failure(place, note)
            val shown = if (place == Place.NO_MESSAGE) JsonPrimitive(note).toString().removeSurrounding("\"") else note
            assertTrue(error.message.orEmpty().contains(shown), "$place: ${error.message}")
        }

    /**
     * A gap after `Bearer` written as an escape, in an error body cut by the read limit and so quoted
     * as written: masking does not see the token there, so the body is not quoted at all.
     */
    @ParameterizedTest
    @ValueSource(strings = ["u00a0", "t", "u200b", "u0020"])
    fun `a token after a gap written as an escape in a cut error body is withheld`(escape: String) =
        runTest {
            val message = "upstream: Bearer$BS$escape$TOKEN rejected"
            val body = """{"type":"error","error":{"type":"api_error","message":"$message","trace":"$TRACE"}}"""
            server.enqueueError(500, body)
            val error = assertThrows<ModelError> { Kit.model(server).complete(Kit.request()) }
            val printed = "${error.message}\n${error.stackTraceToString()}"
            assertFalse(
                TOKEN in printed || TOKEN in JsonEscapes.lenientDecode(printed),
                "$escape: the error shows the token",
            )
            assertTrue(error.message.orEmpty().contains(Redactor.WITHHELD), "$escape: ${error.message}")
        }

    /**
     * The same as a JSON writer escapes it, in an error body cut by the read limit and so quoted as
     * written: masked as written, it would show the token, so the body is not quoted at all.
     */
    @ParameterizedTest
    @EnumSource(Escaped::class)
    fun `a token after an escape in a cut error body is withheld`(case: Escaped) =
        runTest {
            val error = failure(Place.CUT_JSON, case.message, case.writer.write(case.message))
            val printed = "${error.message}\n${error.stackTraceToString()}"
            assertFalse(
                TOKEN in printed || TOKEN in JsonEscapes.lenientDecode(printed),
                "$case: the error shows the token",
            )
            assertTrue(error.message.orEmpty().contains(Redactor.WITHHELD), "$case: ${error.message}")
        }

    /**
     * The same message read decoded, in every other place (a redirect target only when it has no line
     * break, which a header field cannot carry): the token is masked in place and the rest shown.
     */
    @ParameterizedTest
    @EnumSource(Escaped::class)
    fun `a token after an escape read decoded is masked in place`(case: Escaped) =
        runTest {
            val places =
                Place.entries.filter {
                    val lineBreak = case.message.any { c -> c == '\n' || c == '\r' }
                    it != Place.CUT_JSON && (it != Place.REDIRECT || !lineBreak)
                }
            val errors = places.map { it to failure(it, case.message, case.writer.write(case.message)) }
            assertAll(
                errors.map { (place, error) ->
                    {
                        val printed = "${error.message}\n${error.stackTraceToString()}"
                        assertFalse(
                            TOKEN in printed || TOKEN in JsonEscapes.lenientDecode(printed),
                            "$case in $place: the error shows the token",
                        )
                        val writtenBack = place == Place.NO_MESSAGE || place == Place.STREAM_NO_MESSAGE
                        val rewritten = JsonPrimitive(case.masked).toString().removeSurrounding("\"")
                        val shown = if (writtenBack) rewritten else case.masked
                        assertTrue(error.message.orEmpty().contains(shown), "$case in $place: ${error.message}")
                    }
                },
            )
        }

    /**
     * A member value written without quotes that is no JSON value (a bare literal): an error body
     * that holds one is not JSON and is quoted as written, a stream's error event takes it for a
     * string and writes it back quoted. Either way the token after `Bearer` and the key are masked.
     */
    @ParameterizedTest
    @EnumSource(Place::class, names = ["MESSAGE", "NO_MESSAGE", "STREAM_MESSAGE", "STREAM_NO_MESSAGE"])
    fun `a bare literal in an error is masked`(place: Place) =
        runTest {
            val bearer = "Bearer${point(0xA0)}$TOKEN"
            val key = "sk-" + "FAKE".repeat(4) + "0042"
            val errors = listOf(bearer, key).map { it to failure(place, it, quoted = it) }
            assertAll(
                errors.map { (literal, error) ->
                    {
                        val printed = "${error.message}\n${error.stackTraceToString()}"
                        assertFalse(TOKEN in printed || key in printed, "$place, $literal: ${error.message}")
                        val bare = if (literal == bearer) "Bearer${point(0xA0)}***" else "***"
                        val stream = place == Place.STREAM_MESSAGE || place == Place.STREAM_NO_MESSAGE
                        val masked = if (stream) "\"$bare\"" else bare
                        assertTrue(error.message.orEmpty().contains(masked), "$place, $literal: ${error.message}")
                    }
                },
            )
        }

    /** A temporary redirect to [target], which may hold characters a header field of addHeader refuses. */
    private fun redirect(target: String): MockResponse =
        MockResponse
            .Builder()
            .code(TEMPORARY_REDIRECT)
            .addHeaderLenient("Location", target)
            .build()

    private companion object {
        /** The token after `Bearer`: a made-up value of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"

        const val TEMPORARY_REDIRECT = 307

        /** A backslash, built from its code point. */
        val BS = Char(92).toString()

        /** What fills an error body past the read limit (64 KiB), so the read cuts it. */
        val TRACE = "a".repeat(64 * 1024)

        /** The last code point Python's json.dumps writes as it is: `~`. */
        const val LAST_PRINTABLE = 0x7E

        /** [char] as a JSON escape: a backslash, `u` and four lower-case hex digits. */
        fun escaped(char: Char): String = "${BS}u" + char.code.toString(16).padStart(4, '0')

        fun point(code: Int): String = String(Character.toChars(code))
    }
}
