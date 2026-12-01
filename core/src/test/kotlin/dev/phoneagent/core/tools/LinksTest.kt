package dev.phoneagent.core.tools

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * A link holds no whitespace, the 25 White_Space characters, on every platform. The JVM's `\S`
 * let the Unicode spaces in and `$` let a line break end the link; Android's let VT and FF end it.
 */
class LinksTest {
    @Test
    fun `whitespace anywhere in a link refuses it`() {
        val cells =
            SPACES.flatMap { (name, space) ->
                listOf(
                    "inside" to "https://a.com/x${space}y",
                    "at the end" to "https://a.com/x$space",
                    "after the scheme" to "https:$space//a.com",
                ).map { (where, link) -> { assertFalse(Links.allowed(link), "$name $where") } }
            }
        assertAll(cells)
    }

    @Test
    fun `a link without whitespace still opens, in any case of scheme`() {
        assertAll(
            listOf(
                "https://a.com/x",
                "HTTP://a.com",
                "geo:0,0?q=西湖",
                "mailto:a@example.com",
                "market://details?id=com.a",
            ).map { link -> { assertTrue(Links.allowed(link), link) } },
        )
    }

    @Test
    fun `a scheme with nothing after it or no scheme at all is refused`() {
        assertAll(
            listOf("https:", ":x", "1http://a.com", "").map { link ->
                { assertFalse(Links.allowed(link), link) }
            },
        )
    }
}

/** Each White_Space character by name, built from its code point so the test data has no escapes. */
private val SPACES: List<Pair<String, String>> =
    listOf(
        "TAB" to 0x09,
        "LF" to 0x0A,
        "VT" to 0x0B,
        "FF" to 0x0C,
        "CR" to 0x0D,
        "SPACE" to 0x20,
        "NEL" to 0x85,
        "NBSP" to 0xA0,
        "OGHAM" to 0x1680,
        "EN QUAD" to 0x2000,
        "HAIR" to 0x200A,
        "LS" to 0x2028,
        "PS" to 0x2029,
        "NNBSP" to 0x202F,
        "MMSP" to 0x205F,
        "IDEOGRAPHIC" to 0x3000,
    ).map { (name, code) -> name to String(Character.toChars(code)) }
