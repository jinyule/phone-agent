package dev.phoneagent.core.model.anthropic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * [AnthropicError.parse] on an error body kotlinx reads as JSON with a bare literal in it: text with
 * no quotes, ASCII white space or `{}[],:`, alone or as a member's value. A literal that is no JSON
 * value makes the body not JSON, quoted as [Redactor.quote] shows it; `true`, `false`, `null` and
 * numbers keep it JSON, written back as before (compact, so a body quoted as written would keep its
 * spaces).
 */
class BareLiteralTest {
    /** An error body and the message it gives. */
    enum class Body(
        val body: String,
        val message: String,
    ) {
        KEY(KEY_TEXT, "***"),
        BEARER("Bearer${NBSP}$TOKEN", "Bearer$NBSP***"),
        PAGE("<html><body>Bearer${NBSP}$TOKEN</body></html>", "<html><body>Bearer$NBSP***"),
        WORD("Unauthorized", "Unauthorized"),
        KEY_AS_A_MEMBER("{\"error\":{\"type\":\"x\",\"note\":$KEY_TEXT}}", "{\"error\":{\"type\":\"x\",\"note\":***}}"),
        BEARER_AS_A_MEMBER(
            "{\"error\":{\"type\":\"x\",\"message\":Bearer${NBSP}$TOKEN}}",
            "{\"error\":{\"type\":\"x\",\"message\":Bearer$NBSP***",
        ),
        BEARER_IN_AN_ARRAY(
            "[{\"error\":{\"type\":\"x\"}},Bearer${NBSP}$TOKEN]",
            "[{\"error\":{\"type\":\"x\"}},Bearer$NBSP***",
        ),

        /** White space around the body is no part of the message. */
        WITH_WHITE_SPACE_AROUND(" \n Bearer${NBSP}$TOKEN \n ", "Bearer$NBSP***"),

        /** Only lower-case `true`, `false`, `null` are JSON values: `TRUE` is text, the body quoted as written. */
        UPPER_CASE_TRUE(values("TRUE"), values("TRUE").replace(TOKEN, "***")),

        /** Controls: the key quoted is a string, masked where it stands. */
        QUOTED_KEY(
            "{\"error\":{\"type\":\"x\",\"note\":\"$KEY_TEXT\"}}",
            "{\"error\":{\"type\":\"x\",\"note\":\"***\"}}",
        ),
        TRUE(values("true"), written("true")),
        FALSE(values("false"), written("false")),
        NULL(values("null"), written("null")),
        INTEGER(values("429"), written("429")),
        NEGATIVE_DECIMAL(values("-1.5"), written("-1.5")),
        EXPONENT(values("2.5E-3"), written("2.5E-3")),
    }

    @ParameterizedTest
    @EnumSource(Body::class)
    fun `a bare literal that is no JSON value makes the body text to quote`(case: Body) {
        assertEquals(case.message, AnthropicError.parse(case.body, Redactor.SHAPES_ONLY).message, "$case")
    }

    private companion object {
        val NBSP = String(Character.toChars(0xA0))

        /** A made-up key of the `sk-` shape. */
        val KEY_TEXT = "sk-" + "FAKE".repeat(4) + "0042"

        /** The token after `Bearer`: a made-up value of no credential shape. */
        const val TOKEN = "gw-upstream-token-" + "placeholder-0123456789"

        /** An error object with no message, [literal] in it, written with spaces. */
        fun values(literal: String): String =
            "{\"error\": {\"type\": \"x\", \"value\": $literal, \"note\": \"Bearer $TOKEN\"}}"

        /** The same written back: compact, the token masked. */
        fun written(literal: String): String = "{\"error\":{\"type\":\"x\",\"value\":$literal,\"note\":\"Bearer ***\"}}"
    }
}
