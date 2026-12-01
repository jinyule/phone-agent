package dev.phoneagent.app.adapters.screen

import dev.phoneagent.app.adapters.screen.TextEntry.Level
import dev.phoneagent.app.adapters.screen.TextEntry.Result
import dev.phoneagent.app.adapters.screen.TextEntry.Sent
import dev.phoneagent.app.adapters.screen.TextEntry.Shown
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The fallback decisions of [TextEntry], against a scripted field. */
class TextEntryTest {
    /** A field whose content each level may change, and a log of what ran. */
    private class Field(
        var text: String?,
    ) {
        val log = ArrayList<String>()
        var gone = false

        fun level(
            level: Level,
            sent: Sent,
            writes: String? = null,
        ): Pair<Level, TextEntry.Attempt> =
            level to
                TextEntry.Attempt {
                    log += level.name
                    if (writes != null) text = writes
                    sent
                }

        val read: suspend (Boolean) -> Shown = { settle ->
            log += if (settle) "read-settled" else "read"
            if (gone) Shown.Gone else Shown.Text(text)
        }
    }

    private fun request(
        text: String,
        before: String? = "",
        append: Boolean = false,
        formatting: TextEntry.Formatting? = null,
    ) = TextEntry.Request(text, append, before, formatting)

    @Test
    fun stopsAtTheFirstLevelThatChangesTheField() =
        runTest {
            val field = Field("")
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Delivered, writes = "hello"),
                    field.level(Level.PASTE, Sent.Delivered, writes = "hellohello"),
                )

            val result = TextEntry.enter(request("hello"), secret = false, levels, field.read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = true), result)
            assertEquals(listOf("SET_TEXT", "read"), field.log)
            assertEquals("hello", field.text)
        }

    @Test
    fun aFieldThatAlreadyShowsTheRequestRunsNoLevel() =
        runTest {
            // Fix list r2 B2: typing it again would only fall through every level and fail.
            for ((before, request) in listOf(
                "hello" to request("hello", before = "hello"),
                "555-1234" to request("5551234", before = "555-1234", formatting = TextEntry.Formatting.SEPARATORS),
                "1 000" to request("1000", before = "1 000", formatting = TextEntry.Formatting.SPACES),
                "" to request("", before = ""),
                "Hi" to request("", before = "Hi", append = true),
            )) {
                val field = Field(before)
                val levels =
                    listOf(field.level(Level.SET_TEXT, Sent.Delivered), field.level(Level.PASTE, Sent.Delivered))

                assertEquals(before, Result.AlreadyShown, TextEntry.enter(request, secret = false, levels, field.read))
                assertEquals(before, emptyList<String>(), field.log)
            }

            // Fix list r3 S1: only a field that formats its text is taken as showing it formatted.
            for ((before, request) in listOf(
                "555-1234" to request("5551234", before = "555-1234"),
                "New York" to request("NewYork", before = "New York"),
                "co-op" to request("coop", before = "co-op"),
            )) {
                val field = Field(before)
                val levels = listOf(field.level(Level.SET_TEXT, Sent.Delivered))

                TextEntry.enter(request, secret = false, levels, field.read)
                assertEquals(before, "SET_TEXT", field.log.first())
            }

            // A password field's read-back is a mask: it is never taken as already right.
            val password = Field("")
            val levels = listOf(password.level(Level.SET_TEXT, Sent.Delivered))
            TextEntry.enter(request("", before = ""), secret = true, levels, password.read)
            assertEquals(listOf("SET_TEXT"), password.log)
        }

    @Test
    fun waitsForTheAppOnceBeforeFallingBack() =
        runTest {
            val field = Field("")
            var updated = false
            val lazyField =
                Level.SET_TEXT to TextEntry.Attempt { Sent.Delivered.also { updated = true } }
            val read: suspend (Boolean) -> Shown = { settle -> Shown.Text(if (settle && updated) "hi" else "") }

            val result = TextEntry.enter(request("hi"), secret = false, listOf(lazyField), read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = true), result)
            assertEquals(emptyList<String>(), field.log)
        }

    @Test
    fun fallsBackWhenADeliveredLevelLeavesTheFieldUnchanged() =
        runTest {
            val field = Field("")
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Delivered),
                    field.level(Level.IME_CONNECTION, Sent.Skipped("no input connection")),
                    field.level(Level.PASTE, Sent.Delivered, writes = "hi"),
                )

            val result = TextEntry.enter(request("hi"), secret = false, levels, field.read)

            assertEquals(Result.Entered(Level.PASTE, confirmed = true), result)
            assertEquals(listOf("SET_TEXT", "read", "read-settled", "IME_CONNECTION", "PASTE", "read"), field.log)
        }

    @Test
    fun aChangeOtherThanTheExpectedTextStillStopsTheChain() =
        runTest {
            // An input mask or autocomplete rewrote the text: typing again would double it.
            val field = Field("")
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Delivered, writes = "Hi!"),
                    field.level(Level.PASTE, Sent.Delivered),
                )

            val result = TextEntry.enter(request("hi"), secret = false, levels, field.read)

            assertEquals(Result.Mismatch(Level.SET_TEXT, "Hi!"), result)
            assertEquals(
                "read back once more after the field settled",
                listOf("SET_TEXT", "read", "read-settled"),
                field.log,
            )
        }

    @Test
    fun aRefusedLevelThatChangedTheFieldCountsAsEntered() =
        runTest {
            val field = Field("")
            val levels = listOf(field.level(Level.SET_TEXT, Sent.Refused, writes = "hi"))

            assertEquals(
                Result.Entered(Level.SET_TEXT, confirmed = true),
                TextEntry.enter(request("hi"), secret = false, levels, field.read),
            )
        }

    @Test
    fun reportsEveryLevelWhenNothingChangedTheField() =
        runTest {
            val field = Field("")
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Refused),
                    field.level(Level.IME_CONNECTION, Sent.Skipped("needs Android 13")),
                    field.level(Level.PASTE, Sent.Skipped("the clipboard cannot be restored afterwards")),
                )

            val result = TextEntry.enter(request("hi"), secret = false, levels, field.read)

            assertEquals(
                Result.NotEntered(
                    "the field did not accept the text (ime_connection: needs Android 13; " +
                        "paste: the clipboard cannot be restored afterwards)",
                ),
                result,
            )
        }

    @Test
    fun secretFieldsTrustTheFirstDeliveredLevelWithoutReadingBack() =
        runTest {
            val field = Field(null)
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Delivered),
                    field.level(Level.PASTE, Sent.Delivered),
                )

            val result = TextEntry.enter(request("1234", before = null), secret = true, levels, field.read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = false), result)
            assertEquals(listOf("SET_TEXT"), field.log)
        }

    @Test
    fun aFieldThatWasReplacedStopsTheChainWithoutClaimingTheText() =
        runTest {
            val field = Field("")
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Delivered).also { field.gone = true },
                    field.level(Level.PASTE, Sent.Delivered),
                )

            val result = TextEntry.enter(request("hi"), secret = false, levels, field.read)

            assertEquals(Result.Unconfirmed(Level.SET_TEXT), result)
            assertEquals(listOf("SET_TEXT", "read", "read-settled"), field.log)
        }

    @Test
    fun appendExpectsTheOldTextFirst() =
        runTest {
            val field = Field("Hello")
            val levels = listOf(field.level(Level.SET_TEXT, Sent.Delivered, writes = "Hello world"))

            val result = TextEntry.enter(request(" world", before = "Hello", append = true), false, levels, field.read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = true), result)
            assertEquals("Hello world", request(" world", before = "Hello", append = true).expected)
            assertEquals("world", request("world", before = "Hello").expected)
        }

    @Test
    fun formattingInsertedByTheFieldDoesNotCountAsAMismatch() {
        val separators = TextEntry.Formatting.SEPARATORS
        assertTrue(separators.matches("+1 (555) 010-9999", "+15550109999"))
        assertFalse(separators.matches("+1 (555) 010-9998", "+15550109999"))
        assertFalse(separators.matches(null, ""))
        // Fix list r4 C2: in a number, a minus sign is not formatting; spaces are.
        val spaces = TextEntry.Formatting.SPACES
        assertTrue(spaces.matches("1 000 000", "1000000"))
        assertFalse(spaces.matches("-5", "5"))
        assertFalse(spaces.matches("5", "-5"))
        assertFalse(spaces.matches("(5)", "5"))
        assertFalse(spaces.matches(null, ""))
    }

    @Test
    fun spacesAFormatterInsertsOutsideAsciiAreFormattingToo() {
        // What the device does: its regex classes are Unicode. NBSP and the narrow NBSP of times, U+3000, U+2028.
        val missed =
            listOf(0xA0, 0x202F, 0x3000, 0x2028).flatMap { code ->
                val space = String(Character.toChars(code))
                val name = "U+%04X".format(Locale.ROOT, code)
                listOfNotNull(
                    "$name separator".takeUnless {
                        TextEntry.Formatting.SEPARATORS.matches(
                            "12:30${space}PM",
                            "12:30 PM",
                        )
                    },
                    "$name space".takeUnless { TextEntry.Formatting.SPACES.matches("1${space}000", "1000") },
                )
            }
        assertEquals(emptyList<String>(), missed)
    }

    @Test
    fun aFieldStillFormattingIsReadAgainOnceItSettled() =
        runTest {
            var settled = false
            val level = Level.SET_TEXT to TextEntry.Attempt { Sent.Delivered }
            val read: suspend (Boolean) -> Shown = { settle ->
                settled = settled || settle
                Shown.Text(if (settled) "555-1234" else "555")
            }

            val result = TextEntry.enter(request("5551234"), secret = false, listOf(level), read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = true), result)
        }

    @Test
    fun aPasswordWhoseMaskChangedAfterARefusalIsTrusted() =
        runTest {
            val field = Field("••")
            val levels = listOf(field.level(Level.SET_TEXT, Sent.Refused, writes = "••••"))

            val result = TextEntry.enter(request("1234", before = "••"), secret = true, levels, field.read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = false), result)
        }

    @Test
    fun failuresExplainThemselvesToTheModel() {
        assertEquals(
            "the field shows '1234', not the requested text; it was not submitted",
            Result.Mismatch(Level.SET_TEXT, "1234").explain(submitRequested = true),
        )
        assertEquals(
            "the field shows '${"x".repeat(TextEntry.MAX_QUOTED)}…', not the requested text",
            Result.Mismatch(Level.SET_TEXT, "x".repeat(TextEntry.MAX_QUOTED + 1)).explain(submitRequested = false),
        )
        assertEquals(
            "the text was sent, but the field was replaced before it could be checked; it was not submitted; " +
                "look at the screen before typing again",
            Result.Unconfirmed(Level.PASTE).explain(submitRequested = true),
        )
        assertEquals("nope", Result.NotEntered("nope").explain(submitRequested = true))
        assertFalse(TextEntry.Formatting.SEPARATORS.matches("1,000", "1000"))
        assertFalse(TextEntry.Formatting.SPACES.matches("1,000", "1000"))
    }

    @Test
    fun appendingToAPasswordGoesOnlyThroughTheInputConnection() =
        runTest {
            val field = Field("••••")
            val levels =
                listOf(
                    field.level(Level.SET_TEXT, Sent.Delivered, writes = "••••••••"),
                    field.level(Level.IME_CONNECTION, Sent.Delivered),
                    field.level(Level.PASTE, Sent.Delivered),
                )

            val result =
                TextEntry.enter(
                    request("abc", before = "••••", append = true),
                    secret = true,
                    levels,
                    field.read,
                )

            assertEquals(Result.Entered(Level.IME_CONNECTION, confirmed = false), result)
            assertEquals(listOf("IME_CONNECTION"), field.log)
        }

    @Test
    fun aPasswordThatCannotBeAppendedToIsNotReplacedEither() =
        runTest {
            for (before in listOf("••••", null)) {
                val field = Field(before)
                val levels =
                    listOf(
                        field.level(Level.SET_TEXT, Sent.Delivered),
                        field.level(Level.IME_CONNECTION, Sent.Skipped("cannot place the cursor")),
                    )

                val result =
                    TextEntry.enter(
                        request("abc", before = before, append = true),
                        secret = true,
                        levels,
                        field.read,
                    )

                assertEquals("$before", Result.NotEntered(TextEntry.WHOLE_PASSWORD), result)
                assertEquals(listOf("IME_CONNECTION"), field.log)
            }
        }

    @Test
    fun anEmptyPasswordIsAppendedToLikeAnyField() =
        runTest {
            val field = Field("")
            val levels = listOf(field.level(Level.SET_TEXT, Sent.Delivered))

            val result = TextEntry.enter(request("abc", before = "", append = true), secret = true, levels, field.read)

            assertEquals(Result.Entered(Level.SET_TEXT, confirmed = false), result)
        }
}
