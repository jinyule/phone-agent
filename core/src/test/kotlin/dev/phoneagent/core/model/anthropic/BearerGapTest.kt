package dev.phoneagent.core.model.anthropic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.atomic.AtomicReference

/**
 * The gap between `Bearer` and its token, and a quoted token (model-layer §2 rule 4): format
 * (Cf), control (Cc) and unassigned (Cn) code points count as gap, by code point, besides
 * White_Space; a token that opens with a quote (after any backslashes) runs to the next same quote,
 * or to the end of the text. Each rule on text built for it, as [Redactor.text] and
 * [Redactor.quote] mask it, and on inputs as long as no error body is, in linear time and constant
 * stack. Characters are built from their code points.
 */
class BearerGapTest {
    /** A code point between `Bearer` and the token; [type] is its general category on this JVM. */
    enum class Gap(
        val point: Int,
        val type: Byte,
    ) {
        /** Mongolian vowel separator: Cf since Unicode 6.3, White_Space before. */
        MONGOLIAN_VOWEL_SEPARATOR(0x180E, Character.FORMAT),
        ZERO_WIDTH_SPACE(0x200B, Character.FORMAT),
        SOFT_HYPHEN(0x00AD, Character.FORMAT),

        /** Cf since Unicode 14; unassigned (Cn) in the Unicode 13 of API 30. */
        ARABIC_POUND_MARK_ABOVE(0x0890, Character.FORMAT),

        /** Outside the BMP: a surrogate pair. */
        TAG_SPACE(0xE0020, Character.FORMAT),
        FILE_SEPARATOR(0x001C, Character.CONTROL),
        NULL(0x0000, Character.CONTROL),
        DELETE(0x007F, Character.CONTROL),
        PADDING_CHARACTER(0x0080, Character.CONTROL),
        APPLICATION_PROGRAM_COMMAND(0x009F, Character.CONTROL),
        UNASSIGNED_GREEK(0x0378, Character.UNASSIGNED),
        NONCHARACTER(0xFDD0, Character.UNASSIGNED),
        UNASSIGNED_PLANE_3(0x3FFFD, Character.UNASSIGNED),
    }

    @ParameterizedTest
    @EnumSource(Gap::class)
    fun `a token after a format, control or unassigned code point is masked`(gap: Gap) {
        assertEquals(gap.type.toInt(), Character.getType(gap.point), "$gap is of the category it stands for")
        val g = text(gap.point)
        assertAll(
            { assertEquals("rejected Bearer$g*** here", SHAPES.text("rejected Bearer${g}tok here")) },
            { assertEquals("rejected Bearer$g*** here", SHAPES.quote("rejected Bearer${g}tok here")) },
            { assertEquals("Bearer$g$g ***", SHAPES.text("Bearer$g$g tok"), "several, and a space") },
            { assertEquals("Bearer $g***", SHAPES.text("Bearer ${g}tok"), "after a space") },
            { assertEquals("Bearer ***", SHAPES.text("Bearer to${g}k"), "inside the token: part of it") },
        )
    }

    /** One case of the quote rule: [text] masks to [masked]. */
    enum class Quoted(
        val text: String,
        val masked: String,
    ) {
        DOUBLE("Bearer \"tok\" rejected", "Bearer ***\" rejected"),
        SINGLE("Bearer 'tok' rejected", "Bearer ***' rejected"),
        ESCAPED("Bearer $BS\"tok$BS\" rejected", "Bearer ***\" rejected"),
        BACKSLASHES("Bearer $BS$BS$BS'tok' rejected", "Bearer ***' rejected"),
        SPACES_INSIDE("Bearer \"tok en\" rejected", "Bearer ***\" rejected"),
        OTHER_QUOTE_INSIDE("Bearer \"it's\" rejected", "Bearer ***\" rejected"),
        DOUBLE_INSIDE_SINGLE("Bearer 'say \"tok\"' rejected", "Bearer ***' rejected"),
        NOT_CLOSED("rejected Bearer \"tok and the rest", "rejected Bearer ***"),
        AFTER_A_RUN("rejected Bearer Bearer \"tok\" here", "rejected Bearer ***\" here"),
        AFTER_A_FORMAT_GAP("Bearer${text(0x200B)}\"tok\" here", "Bearer${text(0x200B)}***\" here"),
        AFTER_A_MIXED_GAP("Bearer ${text(0x200B)} \"tok\" here", "Bearer ${text(0x200B)} ***\" here"),

        /** Nothing between the quotes: no quoted token, and no word after the gap either. */
        EMPTY("Bearer \"\" rejected", "Bearer \"\" rejected"),

        /** The same after a run: its last word is the token, as with nothing after it. */
        EMPTY_AFTER_A_RUN("rejected Bearer Bearer \"\" here", "rejected Bearer *** \"\" here"),

        /** An empty pair after backslashes: the backslashes are a word, the token. */
        EMPTY_AFTER_BACKSLASH("Bearer $BS\"\" here", "Bearer ***\"\" here"),

        /**
         * A quote with White_Space after it, and the same quote right before `bearer`, opens nothing,
         * and nothing after it is a token: this quote closes the scheme someone quoted.
         */
        SPACE_AFTER_THE_QUOTE("invalid scheme \"Bearer \" given", "invalid scheme \"Bearer \" given"),
        SPACE_AFTER_A_SINGLE_QUOTE("scheme 'Bearer ' then key", "scheme 'Bearer ' then key"),

        /** The same after backslashes, as JSON written back shows it: the backslash stays too. */
        SPACE_AFTER_AN_ESCAPED_QUOTE(
            "scheme $BS\"Bearer $BS\" is not accepted",
            "scheme $BS\"Bearer $BS\" is not accepted",
        ),
        NO_BREAK_SPACE_AFTER_THE_QUOTE(
            "missing 'Bearer${text(0x00A0)}' prefix",
            "missing 'Bearer${text(0x00A0)}' prefix",
        ),

        /** After a run, its last word is the token, as with nothing after it. */
        SPACE_AFTER_THE_QUOTE_AFTER_A_RUN("\"Bearer Bearer \" here", "\"Bearer *** \" here"),
        HTML_ANY_CASE_SPACE_AFTER_THE_QUOTE("missing &QUOT;Bearer &quot; prefix", "missing &QUOT;Bearer &quot; prefix"),

        /** Any White_Space after the quote, not only ASCII. */
        IDEOGRAPHIC_SPACE_AFTER_THE_QUOTE(
            "scheme \"Bearer \"${text(0x3000)}is not accepted",
            "scheme \"Bearer \"${text(0x3000)}is not accepted",
        ),

        /** Backslashes before the quote are not part of how it is written. */
        ESCAPED_QUOTE_AFTER_A_PLAIN_ONE("missing \"Bearer $BS\" prefix", "missing \"Bearer $BS\" prefix"),

        /**
         * Without the same quote, as written, right before `bearer`, a quote with White_Space after
         * it opens a token as any quote does: the token starts with white space.
         */
        TOKEN_STARTING_WITH_A_SPACE("Bearer \" tok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_TAB("Bearer \"\ttok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_LINE_FEED("Bearer \"\ntok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_NO_BREAK_SPACE("Bearer \"${text(0x00A0)}tok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_AN_IDEOGRAPHIC_SPACE("Bearer \"${text(0x3000)}tok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_LINE_SEPARATOR("Bearer \"${text(0x2028)}tok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_NEXT_LINE("Bearer \"${text(0x0085)}tok\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_SPACE_NOT_CLOSED("rejected Bearer \" tok and the rest", "rejected Bearer ***"),
        ESCAPED_TOKEN_STARTING_WITH_A_SPACE("Bearer $BS\" tok$BS\" here", "Bearer ***\" here"),
        TOKEN_STARTING_WITH_A_SPACE_AFTER_A_RUN("rejected Bearer Bearer \" tok\" here", "rejected Bearer ***\" here"),
        OTHER_QUOTE_BEFORE_THE_SCHEME("'Bearer \" tok\" here", "'Bearer ***\" here"),
        OTHER_SPELLING_BEFORE_THE_SCHEME("&quot;Bearer \" tok\" here", "&quot;Bearer ***\" here"),
        OTHER_PADDING_BEFORE_THE_SCHEME("&#39;Bearer &#039; tok&#39; here", "&#39;Bearer ***&#39; here"),
        QUOTE_AFTER_THE_GAP_BEFORE_THE_SCHEME("\" Bearer \" tok\" here", "\" Bearer ***\" here"),

        /** Repeated quotes before white space read as a word after a quoted scheme too: the first is the token. */
        REPEATED_QUOTES_AFTER_A_QUOTED_SCHEME(
            "missing &quot;Bearer &quot;&quot; prefix",
            "missing &quot;Bearer ***;&quot; prefix",
        ),

        /** Only White_Space: a format character after the quote can start a token. */
        FORMAT_CHARACTER_AFTER_THE_QUOTE("Bearer \"${text(0x200B)}tok\" here", "Bearer ***\" here"),

        /** More of the same quote after the opening one open with it, as CSV and some templates double them. */
        TRIPLED("Bearer \"\"\"tok\"\"\" rejected", "Bearer ***\"\"\" rejected"),
        DOUBLED_SINGLE("Bearer ''tok'' rejected", "Bearer ***'' rejected"),
        CSV_FIELD("\"Authorization: Bearer \"\"tok\"\"\",next", "\"Authorization: Bearer ***\"\"\",next"),

        /** Only the same quote opens with it: another quote right after it is where the token starts. */
        OTHER_QUOTE_AFTER_THE_OPENING_ONE("Bearer \"' tok\" rest", "Bearer ***\" rest"),

        /** An HTML entity for a quote is a quote, in any case; it is closed by the same entity. */
        HTML_QUOT("Bearer &quot;tok&quot; rejected", "Bearer ***&quot; rejected"),
        HTML_DECIMAL_DOUBLE("Bearer &#34;tok&#34; rejected", "Bearer ***&#34; rejected"),
        HTML_HEX_DOUBLE("Bearer &#x22;tok&#x22; rejected", "Bearer ***&#x22; rejected"),
        HTML_APOS("Bearer &apos;tok&apos; rejected", "Bearer ***&apos; rejected"),
        HTML_DECIMAL_SINGLE("Bearer &#39;tok&#39; rejected", "Bearer ***&#39; rejected"),
        HTML_HEX_SINGLE("Bearer &#x27;tok&#x27; rejected", "Bearer ***&#x27; rejected"),
        HTML_ANY_CASE("Bearer &QUOT;tok&quot; rejected", "Bearer ***&quot; rejected"),
        HTML_OTHER_QUOTE_INSIDE("Bearer &quot;to\"k en&quot; rejected", "Bearer ***&quot; rejected"),

        /** The closing quote is the whole entity, not an `&` that starts another. */
        HTML_OTHER_ENTITY_INSIDE("Bearer &quot;to&amp;k&quot; rejected", "Bearer ***&quot; rejected"),
        HTML_REPEATED("Bearer &quot;&QUOT;tok&quot;&quot; rejected", "Bearer ***&quot;&quot; rejected"),
        HTML_NOT_CLOSED("rejected Bearer &quot;tok and the rest", "rejected Bearer ***"),
        HTML_SPACE_AFTER_THE_QUOTE("missing &quot;Bearer &quot; prefix", "missing &quot;Bearer &quot; prefix"),

        /**
         * A numeric reference is a quote with any leading zeros, decimal or hex in any case; any
         * numeric reference to the same character closes it, but not that character or its name.
         */
        HTML_PADDED_DECIMAL_SINGLE("Bearer &#039;tok&#039; rejected", "Bearer ***&#039; rejected"),
        HTML_PADDED_DECIMAL_DOUBLE("Bearer &#034;tok&#034; rejected", "Bearer ***&#034; rejected"),
        HTML_TWO_ZEROS("Bearer &#0039;tok&#0039; rejected", "Bearer ***&#0039; rejected"),
        HTML_PADDED_HEX_SINGLE("Bearer &#x0027;tok&#x0027; rejected", "Bearer ***&#x0027; rejected"),
        HTML_PADDED_HEX_DOUBLE("Bearer &#x00022;tok&#x00022; rejected", "Bearer ***&#x00022; rejected"),
        HTML_UPPER_CASE_HEX("Bearer &#X27;tok&#X27; rejected", "Bearer ***&#X27; rejected"),
        HTML_CLOSED_BY_ANOTHER_NUMERIC(
            "Bearer &#039;to'k&#39; and &#x27; rejected",
            "Bearer ***&#39; and &#x27; rejected",
        ),
        HTML_HEX_CLOSED_BY_DECIMAL("Bearer &#x22;tok&#34; rejected", "Bearer ***&#34; rejected"),
        HTML_NAME_NOT_CLOSED_BY_NUMBER("Bearer &quot;to&#34;k&quot; rejected", "Bearer ***&quot; rejected"),
        HTML_REPEATED_NUMERIC("Bearer &#39;&#039;tok&#x27;&#39; rejected", "Bearer ***&#x27;&#39; rejected"),
        HTML_AMPERSAND_RIGHT_BEFORE_THE_CLOSING_QUOTE("Bearer &quot;to&&quot; rejected", "Bearer ***&quot; rejected"),
        HTML_PADDED_SPACE_AFTER_THE_QUOTE("missing &#039;Bearer &#039; prefix", "missing &#039;Bearer &#039; prefix"),

        /** Only 34 and 39 (22 and 27 in hex) are quotes: the reference is part of the word. */
        HTML_OTHER_NUMBER("Bearer &#340;tok rejected", "Bearer ***;tok rejected"),

        /** Model-layer §2, known gaps: an entity that is no quote ends a word only at its `;`. */
        NOT_A_QUOTE_ENTITY("Bearer &lt;tok&gt; rejected", "Bearer ***;tok&gt; rejected"),

        /** Only `"`, `'` and their entities are quotes: a backtick is part of a word. */
        BACKTICK("Bearer `tok en`", "Bearer *** en`"),

        /** Model-layer §2, known gaps: after a quoted scheme, a quoted token that starts with white space is shown. */
        TOKEN_STARTING_WITH_A_SPACE_AFTER_A_QUOTED_SCHEME("use \"Bearer \" tok\"", "use \"Bearer \" tok\""),
    }

    @ParameterizedTest
    @EnumSource(Quoted::class)
    fun `a quoted token is masked to its closing quote`(case: Quoted) {
        assertAll(
            { assertEquals(case.masked, SHAPES.text(case.text), "text") },
            { assertEquals(case.masked, SHAPES.quote(case.text), "quote") },
        )
    }

    /**
     * A bearer word of a run that ends in gap characters (word ends are ASCII): they are its gap, so
     * the run goes on and the token after it is masked. [text] masks to [masked].
     */
    enum class RunWordEndingInAGap(
        val text: String,
        val masked: String,
    ) {
        ZERO_WIDTH_SPACE("Bearer Bearer${text(0x200B)} tok rest", "Bearer *** rest"),
        FILE_SEPARATOR("Bearer Bearer${text(0x001C)} tok rest", "Bearer *** rest"),
        TAG_SPACE("Bearer Bearer${text(0xE0020)} tok rest", "Bearer *** rest"),
        UNASSIGNED_GREEK("Bearer Bearer${text(0x0378)} tok rest", "Bearer *** rest"),
        NO_BREAK_SPACE("Bearer Bearer${text(0x00A0)} tok rest", "Bearer *** rest"),
        FORBEARER("Bearer forbearer${text(0x200B)} tok rest", "Bearer *** rest"),
        DOUBLE_QUOTED("Bearer Bearer${text(0x200B)}\"tok\" rest", "Bearer ***\" rest"),
        DOUBLE_QUOTED_AFTER_FORMAT_GAPS(
            "Bearer${text(0x200B)}Bearer${text(0x200B)}\"tok\" rest",
            "Bearer${text(0x200B)}***\" rest",
        ),
        SINGLE_QUOTED("Bearer Bearer${text(0x200B)}'tok' rest", "Bearer ***' rest"),
        TWO_IN_ONE_WORD("Bearer Bearer${text(0x200B)}Bearer${text(0x200B)} tok rest", "Bearer *** rest"),

        /** A token still ends at ASCII whitespace: a gap character inside it is part of it. */
        GAP_INSIDE_THE_TOKEN("Bearer abc${text(0x00A0)}def rest", "Bearer *** rest"),

        /** Text after the gap characters makes the word no bearer word: it is the token. */
        TEXT_AFTER_THE_GAP("Bearer Bearer${text(0x200B)}tok rest", "Bearer *** rest"),

        /** A quoted token after each kind of gap ending the run word, and after a mixed gap. */
        NO_BREAK_SPACE_QUOTED("Bearer Bearer${text(0x00A0)}\"tok\" rest", "Bearer ***\" rest"),
        FILE_SEPARATOR_QUOTED("Bearer Bearer${text(0x001C)}\"tok\" rest", "Bearer ***\" rest"),
        TAG_SPACE_QUOTED("Bearer Bearer${text(0xE0020)}\"tok\" rest", "Bearer ***\" rest"),
        UNASSIGNED_PLANE_3_QUOTED("Bearer Bearer${text(0x3FFFD)}\"tok\" rest", "Bearer ***\" rest"),
        ZERO_WIDTH_SPACE_AND_A_SPACE_QUOTED("Bearer Bearer${text(0x200B)} \"tok\" rest", "Bearer ***\" rest"),

        /**
         * A quote that does not end a word, after the gap characters: written with backslashes before
         * it or as an entity. The bearer word ends before it, and the token after it is quoted.
         */
        ESCAPED_QUOTE("Bearer Bearer${text(0x200B)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),
        HTML_QUOT("Bearer Bearer${text(0x200B)}&quot;tok&quot; rest", "Bearer ***&quot; rest"),
        HTML_DECIMAL_SINGLE("Bearer Bearer${text(0x200B)}&#39;tok&#39; rest", "Bearer ***&#39; rest"),
        HTML_DECIMAL_DOUBLE("Bearer Bearer${text(0x200B)}&#34;tok&#34; rest", "Bearer ***&#34; rest"),
        HTML_HEX_DOUBLE("Bearer Bearer${text(0x200B)}&#x22;tok&#x22; rest", "Bearer ***&#x22; rest"),
        HTML_APOS("Bearer Bearer${text(0x200B)}&apos;tok&apos; rest", "Bearer ***&apos; rest"),
        HTML_HEX_SINGLE("Bearer Bearer${text(0x200B)}&#x27;tok&#x27; rest", "Bearer ***&#x27; rest"),
        ESCAPED_SINGLE_QUOTE("Bearer Bearer${text(0x200B)}$BS'tok$BS' rest", "Bearer ***' rest"),
        ESCAPED_HTML_QUOT("Bearer Bearer${text(0x200B)}$BS&quot;tok$BS&quot; rest", "Bearer ***&quot; rest"),
        BACKSLASHES_BEFORE_THE_QUOTE("Bearer Bearer${text(0x200B)}$BS$BS$BS\"tok\" rest", "Bearer ***\" rest"),
        NO_BREAK_SPACE_ESCAPED_QUOTE("Bearer Bearer${text(0x00A0)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),
        FILE_SEPARATOR_ESCAPED_QUOTE("Bearer Bearer${text(0x001C)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),
        TAG_SPACE_ESCAPED_QUOTE("Bearer Bearer${text(0xE0020)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),
        FORBEARER_ESCAPED_QUOTE("Bearer forbearer${text(0x200B)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),
        NO_BREAK_SPACE_HTML_QUOT("Bearer Bearer${text(0x00A0)}&quot;tok&quot; rest", "Bearer ***&quot; rest"),
        FILE_SEPARATOR_HTML_QUOT("Bearer Bearer${text(0x001C)}&quot;tok&quot; rest", "Bearer ***&quot; rest"),
        TAG_SPACE_HTML_QUOT("Bearer Bearer${text(0xE0020)}&quot;tok&quot; rest", "Bearer ***&quot; rest"),
        UNASSIGNED_PLANE_3_HTML_QUOT("Bearer Bearer${text(0x3FFFD)}&quot;tok&quot; rest", "Bearer ***&quot; rest"),
        FORBEARER_NO_BREAK_SPACE_HTML_QUOT(
            "Bearer forbearer${text(0x00A0)}&quot;tok&quot; rest",
            "Bearer ***&quot; rest",
        ),
        UNASSIGNED_GREEK_ESCAPED_QUOTE("Bearer Bearer${text(0x0378)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),
        MONGOLIAN_VOWEL_SEPARATOR_HTML_QUOT(
            "Bearer Bearer${text(0x180E)}&quot;tok&quot; rest",
            "Bearer ***&quot; rest",
        ),
        LATER_IN_THE_WORD(
            "Bearer Bearer${text(0x200B)}xBearer${text(0x200B)}&quot;tok&quot; rest",
            "Bearer ***&quot; rest",
        ),
        AFTER_A_LONGER_RUN("Bearer Bearer Bearer${text(0x200B)}$BS\"tok$BS\" rest", "Bearer ***\" rest"),

        /** A glued quote with White_Space after it opens nothing: the bearer word before it is the token. */
        GLUED_QUOTE_OPENING_NOTHING("\"Bearer Bearer${text(0x200B)}$BS\" rest", "\"Bearer ***$BS\" rest"),

        /** A glued quote at the end of the text opens nothing: the word from it on is the token. */
        GLUED_QUOTE_AT_THE_END("rejected Bearer Bearer${text(0x200B)}&quot;", "rejected Bearer ***;"),

        /** A backslash with no quote after it is part of the word: here, a word that goes on the run. */
        BACKSLASH_BEFORE_A_BEARER_WORD(
            "Bearer Bearer${text(0x200B)}${BS}Bearer${text(0x200B)} tok rest",
            "Bearer *** rest",
        ),

        /** Inside a word that is no bearer word such a quote is part of the word, the token. */
        ESCAPED_QUOTE_INSIDE_A_WORD("Bearer tok$BS\"en$BS\" rest", "Bearer ***\"en$BS\" rest"),
        HTML_QUOTE_INSIDE_A_WORD("Bearer tok&quot;en&quot; rest", "Bearer ***;en&quot; rest"),

        /** Model-layer §2, known gaps: with no gap characters before it, the bearer word is the token. */
        NO_GAP_BEFORE_THE_ESCAPED_QUOTE("Bearer Bearer$BS\"tok$BS\" rest", "Bearer ***\"tok$BS\" rest"),
    }

    @ParameterizedTest
    @EnumSource(RunWordEndingInAGap::class)
    fun `a bearer word that ends in gap characters goes on the run`(case: RunWordEndingInAGap) {
        assertAll(
            { assertEquals(case.masked, SHAPES.text(case.text), "text") },
            { assertEquals(case.masked, SHAPES.quote(case.text), "quote") },
        )
    }

    /** Model-layer §2, known gaps: without a gap after the word, nothing is masked. */
    @Test
    fun `a token right after the word is not masked`() {
        assertAll(
            listOf("Bearer\"tok\"", "Bearer:tok", "Bearer=tok", "Bearer'tok'").map { text ->
                { assertEquals(text, SHAPES.text(text), text) }
            },
        )
    }

    /**
     * A letter outside the BMP is no gap, though the low 16 bits of its code point are a
     * White_Space character: U+12000 (U+2000 EN QUAD) and U+10020 (U+0020 SPACE).
     */
    @Test
    fun `a letter outside the BMP after the word is no gap`() {
        assertAll(
            listOf(0x12000, 0x10020).map { point ->
                {
                    assertEquals(Character.OTHER_LETTER, Character.getType(point).toByte(), "$point")
                    val shown = "Bearer${text(point)}tok rest"
                    assertEquals(shown, SHAPES.text(shown), "$point")
                }
            },
        )
    }

    /** Each kind of gap and a quoted token, each alone in a short text. */
    @Test
    fun `a token after a format or control character or in quotes is masked`() {
        val shapes =
            listOf(
                "Bearer${text(0x180E)}tok" to "Bearer${text(0x180E)}***",
                "Bearer${text(0x200B)}tok" to "Bearer${text(0x200B)}***",
                "Bearer${text(0x001C)}tok" to "Bearer${text(0x001C)}***",
                "Bearer \"tok\"" to "Bearer ***\"",
            )
        assertAll(shapes.map { (text, masked) -> { assertEquals(masked, SHAPES.text(text), text) } })
    }

    /** A long input of one rule: [text] masks to [masked]. */
    enum class LongInput(
        val text: () -> String,
        val masked: () -> String,
    ) {
        FORMAT_GAP(
            { "Bearer" + text(0x200B).repeat(N) + "tok rest" },
            { "Bearer" + text(0x200B).repeat(N) + "*** rest" },
        ),
        SUPPLEMENTARY_GAP(
            { "Bearer" + text(0xE0020).repeat(N) + "tok" },
            { "Bearer" + text(0xE0020).repeat(N) + "***" },
        ),
        CONTROL_GAP({ "Bearer" + text(0x001C).repeat(N) + "tok" }, { "Bearer" + text(0x001C).repeat(N) + "***" }),
        NOT_CLOSED({ "Bearer \"" + "tok ".repeat(N) }, { "Bearer ***" }),
        PAIRED({ "Bearer \"".repeat(N) }, { "Bearer ***\"".repeat(N / 2) }),
        ALL_EMPTY({ "Bearer \"\" ".repeat(N) + "tok" }, { "Bearer \"\" ".repeat(N) + "tok" }),
        BACKSLASHES({ "Bearer " + BS.repeat(N) + "\"tok\" rest" }, { "Bearer ***\" rest" }),
        BACKSLASHES_NO_QUOTE({ "Bearer " + BS.repeat(N) + " rest" }, { "Bearer *** rest" }),
        LONG_QUOTED({ "Bearer '" + "x y ".repeat(N) + "' rest" }, { "Bearer ***' rest" }),
        QUOTED_TOKENS({ "Bearer 'tok' ".repeat(N) }, { "Bearer ***' ".repeat(N) }),
        RUN_WITH_FORMAT_GAPS({ ("Bearer " + text(0x200B)).repeat(N) + "tok" }, { "Bearer " + text(0x200B) + "***" }),
        RUN_THEN_QUOTE({ "Bearer ".repeat(N) + "\"tok\"" }, { "Bearer ***\"" }),
        QUOTES_BEFORE_SPACES({ "Bearer \" ".repeat(N) + "tok" }, { "Bearer ***\" ".repeat(N / 2) + "tok" }),
        QUOTED_SCHEMES({ "\"Bearer \" ".repeat(N) + "tok" }, { "\"Bearer \" ".repeat(N) + "tok" }),
        REPEATED_QUOTES({ "Bearer " + "\"".repeat(N) + "tok\" rest" }, { "Bearer ***\" rest" }),
        REPEATED_QUOTES_THEN_SPACE({ "Bearer " + "\"".repeat(N) + " tok" }, { "Bearer " + "\"".repeat(N) + " tok" }),
        ENTITY_QUOTED_TOKENS({ "Bearer &quot;tok&quot; ".repeat(N) }, { "Bearer ***&quot; ".repeat(N) }),
        ENTITY_NOT_CLOSED({ "Bearer &#x27;" + "tok ".repeat(N) }, { "Bearer ***" }),
        RUN_ENDING_IN_GAPS({ ("Bearer" + text(0x200B) + " ").repeat(N) + "tok" }, { "Bearer" + text(0x200B) + " ***" }),
        LONG_GAP_ENDING_A_RUN_WORD(
            { "Bearer Bearer" + text(0x200B).repeat(N) + " tok rest" },
            { "Bearer *** rest" },
        ),
        RUN_WORD_OF_BEARERS_AND_GAPS(
            { "Bearer " + ("bearer" + text(0x200B)).repeat(N) + "\"tok\" rest" },
            { "Bearer ***\" rest" },
        ),
        WORD_OF_BEARERS_AND_GAPS_THEN_TEXT(
            { "Bearer " + ("bearer" + text(0x200B)).repeat(N) + "tok rest" },
            { "Bearer *** rest" },
        ),
        GLUED_QUOTES(
            { ("Bearer Bearer" + text(0x200B) + "&quot;tok&quot; ").repeat(N) },
            { "Bearer ***&quot; ".repeat(N) },
        ),
        LONG_GAP_BEFORE_A_GLUED_QUOTE(
            { "Bearer Bearer" + text(0x200B).repeat(N) + BS + "\"tok" + BS + "\" rest" },
            { "Bearer ***\" rest" },
        ),
        BACKSLASHES_AFTER_BEARERS_AND_GAPS(
            { "Bearer " + ("bearer" + text(0x200B) + BS).repeat(N) + " rest" },
            { "Bearer *** rest" },
        ),
    }

    /**
     * On a thread of [SMALL_STACK] bytes, within [WITHIN_MS]: a scan that recursed per character,
     * or went back over the text for each `Bearer`, would fail one or the other.
     */
    @ParameterizedTest
    @EnumSource(LongInput::class)
    fun `a long input is masked in linear time and constant stack`(case: LongInput) {
        val input = case.text()
        val expected = case.masked()
        val result = AtomicReference<Result<String>>()
        val thread = Thread(null, { result.set(runCatching { SHAPES.text(input) }) }, "small-stack", SMALL_STACK)
        thread.isDaemon = true
        thread.start()
        thread.join(WITHIN_MS)
        assertFalse(thread.isAlive, "$case: still masking after $WITHIN_MS ms")
        assertEquals(expected, result.get().getOrThrow(), "$case")
    }

    private companion object {
        val SHAPES = Redactor.SHAPES_ONLY

        /** A backslash, built from its code point. */
        val BS = Char(BACKSLASH).toString()
        const val BACKSLASH = 92

        /** Repeats in a long input: each is far longer than an error body (64 KiB). */
        const val N = 1 shl 18

        const val SMALL_STACK = 256L * 1024
        const val WITHIN_MS = 10_000L

        fun text(point: Int): String = String(Character.toChars(point))
    }
}
