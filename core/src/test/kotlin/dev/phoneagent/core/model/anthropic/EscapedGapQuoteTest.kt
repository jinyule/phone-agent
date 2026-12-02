package dev.phoneagent.core.model.anthropic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.atomic.AtomicReference

/**
 * [Redactor.quote] on text with escapes in it, as a field read decoded may still hold and as an
 * error body cut by the read limit is quoted as written (model-layer §2 rule 3): masked as written,
 * an escape can hide a token after `Bearer` (a gap written as one) or be taken for the token, so
 * text whose decoding shows more, once masked, than masking it as written shows decoded is not
 * quoted at all ([Redactor.WITHHELD]); text whose decoding shows no more is quoted, masked as
 * before. Cut texts are the start of a cut JSON error body; backslashes are built from their code
 * point.
 */
class EscapedGapQuoteTest {
    /** Text whose decoding, masked, shows a token that masking it as written leaves: withheld. */
    enum class Withheld(
        val text: String,
    ) {
        NO_BREAK_SPACE(cut("Bearer${BS}u00a0$TOKEN rejected")),
        TAB(cut("Bearer${BS}t$TOKEN rejected")),
        ZERO_WIDTH_SPACE(cut("Bearer${BS}u200b$TOKEN rejected")),
        SPACE(cut("Bearer${BS}u0020$TOKEN rejected")),

        /** An escape alone between gaps is taken for the token; decoded, it is part of the gap. */
        ESCAPED_LINE_FEED_BETWEEN_SPACES("Bearer ${BS}n $TOKEN"),
        ESCAPED_LINE_FEED_BEFORE_A_QUOTE("Bearer ${BS}n\"$TOKEN\""),
        ESCAPED_SPACE_BETWEEN_SPACES("Bearer ${BS}u0020 $TOKEN"),
        ESCAPED_TAB_BETWEEN_TABS("Bearer\t${BS}t\t$TOKEN"),

        /** The same in a cut body, where any JSON writer escapes a line feed or a carriage return. */
        CUT_LINE_FEED_BETWEEN_SPACES(cut("Authorization: Bearer ${BS}n $TOKEN rejected")),
        CUT_LINE_FEED_BEFORE_AN_ESCAPED_QUOTE(cut("Authorization: Bearer ${BS}n$BS\"$TOKEN$BS\" rejected")),
        CUT_LINE_FEED_BEFORE_AN_HTML_QUOTE(cut("Bearer ${BS}n&quot;$TOKEN&quot;")),
        CUT_CARRIAGE_RETURN_LINE_FEED_BETWEEN_SPACES(cut("Bearer ${BS}r${BS}n $TOKEN")),

        /** An HTML quote with its ampersand escaped, as Go's encoding/json writes `&` by default. */
        CUT_HTML_QUOTE_WITH_AN_ESCAPED_AMPERSAND(
            cut("upstream: Bearer ${BS}u0026quot;$TOKEN${BS}u0026quot; rejected"),
        ),
        CUT_HTML_APOSTROPHE_WITH_AN_ESCAPED_AMPERSAND(
            cut("upstream: Bearer ${BS}u0026#39;$TOKEN${BS}u0026#39; rejected"),
        ),

        /** The gap at the end of a bearer word escaped, as Python's json.dumps writes U+200B by default. */
        CUT_ESCAPED_QUOTE_AFTER_A_RUN_ENDING_IN_AN_ESCAPED_GAP(cut("Bearer Bearer${BS}u200b$BS\"$TOKEN$BS\"")),
        RUN_ENDING_IN_AN_ESCAPED_GAP_BEFORE_A_SPACE("Bearer Bearer${BS}u200b $TOKEN rejected"),
        RUN_ENDING_IN_AN_ESCAPED_GAP_BEFORE_AN_HTML_QUOTE("Bearer Bearer${BS}u200b&quot;$TOKEN&quot; rejected"),
        WORD_ENDING_IN_BEARER_AND_AN_ESCAPED_GAP("Bearer forbearer${BS}u00a0 $TOKEN rejected"),

        /** An escaped quote before a space opens a token once decoded; as written, it is the token. */
        ESCAPED_QUOTE_BEFORE_A_SPACE("Bearer ${BS}u0022 $TOKEN${BS}u0022 rejected"),

        /** The token after the escape also shown before `Bearer`: that one does not cover it. */
        TOKEN_ALSO_SHOWN_BEFORE_BEARER("key $TOKEN rejected: Bearer ${BS}n $TOKEN"),
    }

    @ParameterizedTest
    @EnumSource(Withheld::class)
    fun `text whose decoding shows a token masking left is withheld`(case: Withheld) {
        assertEquals(Redactor.WITHHELD, SHAPES.quote(case.text), "$case")
    }

    /** Text whose decoding shows nothing that masking it decoded would mask: [text] is quoted as [shown]. */
    enum class Shown(
        val text: String,
        val shown: String,
    ) {
        MASKED_TOKEN(cut("Bearer $TOKEN rejected"), cut("Bearer *** rejected")),
        ESCAPED_QUOTES(cut("Bearer $BS\"$TOKEN$BS\" rejected"), cut("Bearer ***\" rejected")),
        ESCAPED_QUOTES_AFTER_A_RUN(
            cut("Bearer Bearer${ZWSP}$BS\"$TOKEN$BS\""),
            cut("Bearer ***\""),
        ),
        ESCAPES_AFTER_THE_TOKEN(
            cut("Invalid bearer token${BS}nsee https:$BS/$BS/docs.example.com"),
            cut("Invalid bearer *** https:$BS/$BS/docs.example.com"),
        ),
        ESCAPED_QUOTED_SCHEME(cut("missing $BS\"Bearer $BS\" prefix"), cut("missing $BS\"Bearer $BS\" prefix")),
        NO_TOKEN(
            cut("Authorization header must start with Bearer"),
            cut("Authorization header must start with Bearer"),
        ),
        ESCAPES_WITHOUT_BEARER(cut("rate limited${BS}n${BS}tretry later"), cut("rate limited${BS}n${BS}tretry later")),
        PLAIN("Invalid bearer token", "Invalid bearer ***"),
        HTML("upstream: Bearer &quot;$TOKEN&quot; rejected", "upstream: Bearer ***&quot; rejected"),
        TAGS("<p>Bearer token required</p>", "<p>Bearer *** required</p>"),
        ESCAPE_BEFORE_BEARER("line one${BS}nBearer $TOKEN", "line one${BS}nBearer ***"),

        /** A token in HTML quotes, masked, and an escape after it: the entity left after the mask is no token. */
        HTML_QUOTED_THEN_AN_ESCAPE("Bearer &quot;$TOKEN&quot;${BS}nretry", "Bearer ***&quot;${BS}nretry"),
        HTML_QUOTED_THEN_ESCAPED_SLASHES(
            "Bearer &#39;$TOKEN&#39; see https:$BS/$BS/example.test",
            "Bearer ***&#39; see https:$BS/$BS/example.test",
        ),
        PAGE_WITH_AN_INLINE_SCRIPT(
            "<p>Bearer &quot;$TOKEN&quot; rejected</p><script>var u = \"https:$BS/$BS/example.test\";</script>",
            "<p>Bearer ***&quot; rejected</p><script>var u = \"https:$BS/$BS/example.test\";</script>",
        ),

        /** Every escape inside the masked token: decoded, the same token is masked. */
        ESCAPE_INSIDE_THE_MASKED_TOKEN("Bearer &quot;$TOKEN${BS}n$TOKEN&quot; rejected", "Bearer ***&quot; rejected"),
    }

    @ParameterizedTest
    @EnumSource(Shown::class)
    fun `text whose decoding shows no token masking left is quoted masked`(case: Shown) {
        assertEquals(case.shown, SHAPES.quote(case.text), "$case")
    }

    /** A long input with escapes in it: [text] is quoted as [shown]. */
    enum class LongInput(
        val text: () -> String,
        val shown: () -> String,
    ) {
        ESCAPED_QUOTE_PAIRS({ "Bearer $BS\"x$BS\" ".repeat(N) }, { "Bearer ***\" ".repeat(N) }),
        HTML_QUOTED_TOKENS_THEN_ESCAPES(
            { "Bearer &quot;x&quot;${BS}n".repeat(N) },
            { "Bearer ***&quot;${BS}n".repeat(N) },
        ),
        SEMICOLONS_AFTER_AN_ESCAPE_IN_THE_TOKEN(
            { ("Bearer x${BS}n" + ";a".repeat(SEMICOLONS) + " ").repeat(N / SEMICOLONS) },
            { ("Bearer ***" + ";a".repeat(SEMICOLONS) + " ").repeat(N / SEMICOLONS) },
        ),

        /**
         * Decoded, the escaped quote closes the token and a long run of quotes is shown after it; as
         * written, the run is shown after the first plain quote: a search that went back over the
         * run after each partial match would take time quadratic in its length.
         */
        QUOTES_AFTER_AN_ESCAPED_QUOTE(
            { "Bearer \"x" + "${BS}u0022".repeat(N / 2) + "\"".repeat(2 * N) + "b" },
            { "Bearer ***" + "\"".repeat(2 * N) + "b" },
        ),
    }

    /** On a thread of [SMALL_STACK] bytes, within [WITHIN_MS]: a check quadratic in the length would fail. */
    @ParameterizedTest
    @EnumSource(LongInput::class)
    fun `a long input is quoted in linear time and constant stack`(case: LongInput) {
        val input = case.text()
        val expected = case.shown()
        val result = AtomicReference<Result<String>>()
        val thread = Thread(null, { result.set(runCatching { SHAPES.quote(input) }) }, "small-stack", SMALL_STACK)
        thread.isDaemon = true
        thread.start()
        thread.join(WITHIN_MS)
        assertFalse(thread.isAlive, "$case: still quoting after $WITHIN_MS ms")
        assertEquals(expected, result.get().getOrThrow(), "$case")
    }

    private companion object {
        val SHAPES = Redactor.SHAPES_ONLY

        /** A backslash, built from its code point. */
        val BS = Char(92).toString()

        val ZWSP = String(Character.toChars(0x200B))

        /** The token after `Bearer`: a made-up value of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"

        /** Repeats in a long input: each is far longer than an error body (64 KiB). */
        const val N = 1 shl 18
        const val SEMICOLONS = 64

        const val SMALL_STACK = 256L * 1024
        const val WITHIN_MS = 10_000L

        /** The start of an error body with [message] in it, cut inside a later field. */
        fun cut(message: String): String = "{\"error\":{\"message\":\"$message\",\"trace\":\"" + "a".repeat(40)
    }
}
