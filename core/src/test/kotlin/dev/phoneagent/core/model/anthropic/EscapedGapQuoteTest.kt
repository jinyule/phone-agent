package dev.phoneagent.core.model.anthropic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * [Redactor.quote] on text quoted as written, as an error body cut by the read limit is (model-layer
 * §2 rule 3): a gap after `Bearer` written as an escape keeps masking from seeing the token, so text
 * whose lenient decoding, once masked, shows a token after `Bearer` is not quoted at all
 * ([Redactor.WITHHELD]); text whose decoding shows none is quoted, masked as before. Each text is
 * the start of a cut JSON error body; backslashes are built from their code point.
 */
class EscapedGapQuoteTest {
    /** A gap written as an escape: [message] in a cut body is withheld. */
    enum class Withheld(
        val message: String,
    ) {
        NO_BREAK_SPACE("Bearer${BS}u00a0$TOKEN rejected"),
        TAB("Bearer${BS}t$TOKEN rejected"),
        ZERO_WIDTH_SPACE("Bearer${BS}u200b$TOKEN rejected"),
        SPACE("Bearer${BS}u0020$TOKEN rejected"),
    }

    @ParameterizedTest
    @EnumSource(Withheld::class)
    fun `a token after a gap written as an escape is withheld`(case: Withheld) {
        assertEquals(Redactor.WITHHELD, SHAPES.quote(cut(case.message)), "$case")
    }

    /** Text whose decoding shows no token that masking left: [text] is quoted as [shown]. */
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
    }

    @ParameterizedTest
    @EnumSource(Shown::class)
    fun `text whose decoding shows no token masking left is quoted masked`(case: Shown) {
        assertEquals(case.shown, SHAPES.quote(case.text), "$case")
    }

    private companion object {
        val SHAPES = Redactor.SHAPES_ONLY

        /** A backslash, built from its code point. */
        val BS = Char(92).toString()

        val ZWSP = String(Character.toChars(0x200B))

        /** The token after `Bearer`: a made-up value of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"

        /** The start of an error body with [message] in it, cut inside a later field. */
        fun cut(message: String): String = "{\"error\":{\"message\":\"$message\",\"trace\":\"" + "a".repeat(40)
    }
}
