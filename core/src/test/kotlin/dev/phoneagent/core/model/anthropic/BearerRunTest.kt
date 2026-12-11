package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.text.ASCII_SPACES
import dev.phoneagent.core.text.UNICODE_SPACES
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * The Bearer rule of [Redactor.text] (model-layer §2 rule 4) on runs longer than any error body,
 * on a run with nothing after it, and on random text against the rule written as a regular
 * expression ([RULE]): the same result for every text, without the stack that expression takes for
 * a long run of bearer words. The pieces hold no `sk-` or JWT shape, so only the Bearer rule changes
 * the text.
 */
class BearerRunTest {
    @Test
    fun `a run of bearer words of any length is masked as one`() {
        assertEquals("Bearer ***", Redactor.SHAPES_ONLY.text("Bearer ".repeat(RUN) + TOKEN))
        val forbearers = "the " + "forbearer ".repeat(RUN) + TOKEN + " applies"
        assertEquals("the forbearer *** applies", Redactor.SHAPES_ONLY.text(forbearers))
    }

    /** Whitespace and then the end or a quote after the run: its last word is the token. */
    @Test
    fun `with nothing after a run its last word is masked`() {
        assertEquals("rejected Bearer *** ", Redactor.SHAPES_ONLY.text("rejected Bearer Bearer "))
    }

    /** The same rule, where the last word is the token and only ends in `bearer`. */
    @Test
    fun `a token that ends in bearer is masked when nothing follows it`() {
        val text = "rejected Bearer ${TOKEN}bearer \""
        assertEquals("rejected Bearer *** \"", Redactor.SHAPES_ONLY.text(text))
    }

    @Test
    fun `random text is masked as the regular expression of the rule masks it`() {
        val random = Random(SEED)
        repeat(CASES) {
            val text = buildString { repeat(random.nextInt(MAX_PIECES)) { append(PIECES.random(random)) } }
            assertEquals(RULE.replace(text, "\${scheme}***"), Redactor.SHAPES_ONLY.text(text), "for [$text]")
        }
    }

    private companion object {
        /**
         * Each spelling of a quote, as a regular expression: the characters, their named HTML entities,
         * and for each character every numeric reference to it, with any leading zeros. Declared before
         * [RULE], which reads it.
         */
        val QUOTES = listOf("\"", "'", "&quot;", "&apos;", "&#(?:0*34|x0*22);", "&#(?:0*39|x0*27);")

        /**
         * [QUOTES] as one alternation for the look-behind before `bearer`, with at most [MAX_ZEROS]
         * leading zeros: Java's look-behind needs a bounded length, and does not match `0*` inside an
         * alternation.
         */
        val QUOTE_BEHIND = QUOTES.joinToString("|") { it.replace("0*", "0{0,$MAX_ZEROS}") }

        /** A quote after any backslashes: where it follows a bearer word's gap characters, the word ends. */
        val GLUED = "$BACKSLASHES*+(?:${QUOTES.joinToString("|")})"

        /**
         * The rule as a regular expression: after a bearer word a [GAP], skipped whole; a word ends
         * at ASCII whitespace or `"',;` and is taken whole; a word of the run ends in `bearer` and
         * then gap characters ([WORD_GAP]), which are its gap, or in `bearer` right before ASCII
         * whitespace, and ends too where [GLUED] follows those gap characters, the token starting
         * there (the word up to there is the token when that quote opens nothing); a token that opens
         * with a quote ([QUOTES], and more of the same spelling), after any backslashes, runs to the
         * next same spelling (kept) or the end, and is a token only when something stands between. A
         * lone quote with White_Space ([SPACE]) after it opens a token too, unless the same quote, as
         * written, stands right before the scheme's `bearer` (the group `before`, empty when no quote
         * stands there: set at every `bearer`, as Java keeps what a look-behind captured in an attempt
         * that failed): then it opens nothing, and the word after it is no token. The stack it takes
         * grows with the run.
         */
        val RULE =
            Regex(
                "(?i)(?<scheme>bearer(?<=(?<before>$QUOTE_BEHIND|(?<!$QUOTE_BEHIND))bearer)$GAP++)" +
                    "(?:$WORD*?bearer(?:$WORD_GAP++(?:(?!$WORD)|(?=$GLUED))|(?=[$ASCII_SPACES]))$GAP*+)*" +
                    "(?:$BACKSLASHES*+(?:" +
                    QUOTES.joinToString("|") { quote ->
                        "(?:$quote)++(?!$SPACE)(?:(?!$quote)[\\s\\S])++" +
                            "|(?!\\k<before>$SPACE)(?:$quote)(?=$SPACE)(?:(?!$quote)[\\s\\S])++"
                    } +
                    ")|$WORD*?bearer$WORD_GAP++(?=$GLUED)" +
                    "|(?!$BACKSLASHES*+(?:${QUOTES.joinToString("|")})$SPACE)$WORD++)",
            )

        /** Every way to spell the word, parts of it, each character that ends a word, each quote, and text. */
        val PIECES =
            listOf("bearer", "Bearer", "BEARER", "bEaReR", "bear", "er", "for", "forbearer", "x", "tok", ":", "é") +
                listOf(" ", "  ", "\t", "\n", "\r", Char(VT).toString(), Char(FF).toString(), "\\n") +
                listOf(Char(NBSP).toString(), Char(EM_SPACE).toString(), Char(NEL).toString(), "\"", "'", ",", ";") +
                listOf("&quot;", "&#34;", "&#x22;", "&apos;", "&#39;", "&#x27;", "&QUOT;", "&", "quot") +
                listOf("&#039;", "&#0034;", "&#x0027;", "&#X00022;", "&#", "0", "39;") +
                listOf(ZWSP, MVS, FS, NUL, TAG_SPACE, UNASSIGNED, BACKSLASH).map { String(Character.toChars(it)) }

        /** A character of a word: none of ASCII whitespace and `"',;`. */
        const val WORD = "[^$ASCII_SPACES\"',;]"

        /** What stands between a bearer word and its token: White_Space, format, control, unassigned. */
        const val GAP = "[$UNICODE_SPACES\\p{Cf}\\p{Cc}\\p{Cn}]"

        /** A gap character that is part of a word: any but ASCII whitespace. */
        const val WORD_GAP = "[$UNICODE_SPACES\\p{Cf}\\p{Cc}\\p{Cn}&&[^$ASCII_SPACES]]"

        /** White_Space: after a quote, it makes the quote open nothing. */
        const val SPACE = "[$UNICODE_SPACES]"

        /** A backslash, as a regex: what may stand before a token's opening quote. */
        const val BACKSLASHES = "\\\\"

        const val SEED = 10
        const val CASES = 300_000
        const val MAX_PIECES = 14

        /** More leading zeros than a text of [MAX_PIECES] pieces can hold. */
        const val MAX_ZEROS = 3 * MAX_PIECES

        /** Words in a run; many more than an error body (64 KiB) holds. */
        const val RUN = 100_000
        const val VT = 0x0B
        const val FF = 0x0C

        /** Format, control and unassigned code points: gap after a bearer word, part of a word. */
        const val ZWSP = 0x200B
        const val MVS = 0x180E
        const val FS = 0x1C
        const val NUL = 0x00
        const val TAG_SPACE = 0xE0020
        const val UNASSIGNED = 0x0378
        const val BACKSLASH = 0x5C

        /** Whitespace after a bearer word, but part of a word. */
        const val NBSP = 0xA0
        const val EM_SPACE = 0x2003
        const val NEL = 0x85

        /** The token after `Bearer`, of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"
    }
}
