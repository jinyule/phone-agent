package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.tools.Links
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * `phone_launch` ([Links.allowed]) and the policy ([Launches.linkAllowed]) take the same links: both
 * trim the argument, then judge it. Every UTF-16 unit, and a few characters beyond the Basic
 * Multilingual Plane, is tried in each place a link may hold it.
 */
class LinkRulesAgreementTest {
    @Test
    fun `the tool and the policy take the same links, character by character`() {
        val disagreements =
            CHARACTERS.flatMap { character ->
                PLACES.mapNotNull { (where, link) ->
                    val trimmed = link(character).trim()
                    val tool = Links.allowed(trimmed)
                    val policy = Launches.linkAllowed(trimmed)
                    "${name(character)} $where: tool $tool, policy $policy".takeIf { tool != policy }
                }
            }
        assertEquals(emptyList<String>(), disagreements.take(SHOWN), "${disagreements.size} disagreements")
    }

    @Test
    fun `both refuse whitespace and control characters inside a link`() {
        assertAll(
            (SPACES + CONTROLS).flatMap { code ->
                bothRefuse("https://a.com/x${point(code)}y", name(point(code)))
            },
        )
    }

    @Test
    fun `both refuse a scheme spelled with the Kelvin sign`() {
        assertAll(bothRefuse("mar${point(KELVIN)}et://details?id=a.b", "Kelvin sign"))
    }
}

/** At most this many disagreements are listed when the test fails. */
private const val SHOWN = 40

/** KELVIN SIGN, which lowercases to an ASCII `k`. */
private const val KELVIN = 0x212A

/** The 25 White_Space characters. */
private val SPACES: List<Int> =
    (0x09..0x0D) + 0x20 + 0x85 + 0xA0 + 0x1680 + (0x2000..0x200A) + listOf(0x2028, 0x2029, 0x202F, 0x205F, 0x3000)

/** The ISO control characters. */
private val CONTROLS: List<Int> = (0x00..0x1F) + (0x7F..0x9F)

/** Every UTF-16 unit, lone surrogates too, then an emoji, a tag, a math digit and the last code point. */
private val CHARACTERS: List<String> =
    (0x0000..0xFFFF).map { Char(it).toString() } + listOf(0x1F600, 0xE0001, 0x1D7CE, 0x10FFFF).map(::point)

/**
 * Where a character goes: inside the part after the scheme, at its end, right after the colon,
 * before the scheme, and in place of each letter of each whitelisted scheme.
 */
private val PLACES: List<Pair<String, (String) -> String>> =
    listOf<Pair<String, (String) -> String>>(
        "inside" to { c -> "https://a.com/x${c}y" },
        "at the end" to { c -> "https://a.com/x$c" },
        "after the colon" to { c -> "https:$c//a.com" },
        "before the scheme" to { c -> "${c}https://a.com" },
    ) +
        LaunchTarget.Link.SCHEMES.flatMap { scheme ->
            scheme.indices.map { i ->
                "for ${scheme[i]} of $scheme" to { c: String -> scheme.replaceRange(i, i + 1, c) + ":x" }
            }
        }

/** One check for the tool and one for the policy, so a failure of one still runs the other. */
private fun bothRefuse(
    link: String,
    what: String,
): List<() -> Unit> =
    listOf(
        { assertFalse(Links.allowed(link), "tool, $what") },
        { assertFalse(Launches.linkAllowed(link), "policy, $what") },
    )

private fun point(code: Int): String = String(Character.toChars(code))

private fun name(character: String): String =
    character.codePoints().toArray().joinToString(" ") { "U+" + it.toString(HEX).uppercase().padStart(4, '0') }

private const val HEX = 16
