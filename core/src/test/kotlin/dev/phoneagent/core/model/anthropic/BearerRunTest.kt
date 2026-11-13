package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.text.ASCII_SPACES
import dev.phoneagent.core.text.UNICODE_SPACES
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * The Bearer rule of [Redactor.text] (model-layer §2 rule 4) on runs longer than any error body,
 * on a run with nothing after it, and on random text against the regular expression fix-list r10
 * S1 gave for the rule, with the whitespace of WP-ICU N3: the same result for every text, without
 * the stack that expression takes for a long run of bearer words. The pieces hold no `sk-` or JWT
 * shape, so only the Bearer rule changes the text.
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
    fun `random text is masked as the regular expression of fix-list r10 masks it`() {
        val random = Random(SEED)
        repeat(CASES) {
            val text = buildString { repeat(random.nextInt(MAX_PIECES)) { append(PIECES.random(random)) } }
            assertEquals(RULE.replace(text, "$1***"), Redactor.SHAPES_ONLY.text(text), "for [$text]")
        }
    }

    private companion object {
        /**
         * The rule as fix-list r10 S1 wrote it, with the whitespace of WP-ICU N3: after a bearer word
         * any of [UNICODE_SPACES], skipped whole; a word ends at ASCII whitespace or `"',;` and is
         * taken whole. The stack it takes grows with the run.
         */
        val RULE =
            Regex(
                "(?i)(bearer[$UNICODE_SPACES]++)" +
                    "(?:$WORD*+(?<=bearer)(?=[$ASCII_SPACES])[$UNICODE_SPACES]++)*$WORD++",
            )

        /** Every way to spell the word, parts of it, each character that ends a word, and text. */
        val PIECES =
            listOf("bearer", "Bearer", "BEARER", "bEaReR", "bear", "er", "for", "forbearer", "x", "tok", ":", "é") +
                listOf(" ", "  ", "\t", "\n", "\r", Char(VT).toString(), Char(FF).toString(), "\\n") +
                listOf(Char(NBSP).toString(), Char(EM_SPACE).toString(), Char(NEL).toString(), "\"", "'", ",", ";")

        /** A character of a word: none of ASCII whitespace and `"',;`. */
        const val WORD = "[^$ASCII_SPACES\"',;]"

        const val SEED = 10
        const val CASES = 300_000
        const val MAX_PIECES = 14

        /** Words in a run; many more than an error body (64 KiB) holds. */
        const val RUN = 100_000
        const val VT = 0x0B
        const val FF = 0x0C

        /** Whitespace after a bearer word, but part of a word (WP-ICU N3). */
        const val NBSP = 0xA0
        const val EM_SPACE = 0x2003
        const val NEL = 0x85

        /** The token after `Bearer`, of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"
    }
}
