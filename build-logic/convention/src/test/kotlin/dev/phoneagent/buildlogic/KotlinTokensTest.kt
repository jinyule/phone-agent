package dev.phoneagent.buildlogic

import dev.phoneagent.buildlogic.KotlinToken.Mark
import dev.phoneagent.buildlogic.KotlinToken.Text
import dev.phoneagent.buildlogic.KotlinToken.Word
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows

/** A backslash and a quote, so the test data needs no escapes of its own. */
private const val BS = "\\"
private const val Q = "\""

class KotlinTokensTest {
    /** The tokens of [source] in a short form: words bare, marks in `<>`, text in quotes with templates as `{…}`. */
    private fun show(source: String): List<String> = KotlinTokens.of(source).map(::show)

    private fun show(token: KotlinToken): String =
        when (token) {
            is Word -> {
                token.text
            }

            is Mark -> {
                "<${token.char}>"
            }

            is Text -> {
                token.parts.joinToString("", "'", "'") { part ->
                    when (part) {
                        is TextPart.Chars -> part.text
                        is TextPart.Template -> part.tokens.joinToString(" ", "{", "}", transform = ::show)
                    }
                }
            }
        }

    @Test
    fun `plain strings decode their escapes`() {
        val source = "x(${Q}a${BS}tb${BS}n${BS}${BS}${BS}$Q${BS}${'$'}c${BS}u0041$Q)"
        assertEquals(listOf("x", "<(>", "'a\tb\n\\\"\$cA'", "<)>"), show(source))
    }

    @Test
    fun `raw strings keep backslashes and end at the last three quotes of a run`() {
        val source = "$Q$Q$Q${BS}s$Q$Q$Q$Q$Q y"
        assertEquals(listOf("'${BS}s$Q$Q'", "y"), show(source))
    }

    @Test
    fun `templates keep their tokens, and a dollar sign before anything else is a character`() {
        val source = "$Q${'$'}a-${'$'}{B + ${Q}c$Q}${'$'}1${'$'}$Q + $Q$Q$Q${'$'}{'${'$'}'}$Q$Q$Q"
        assertEquals(listOf("'{a}-{B <+> 'c'}\$1\$'", "<+>", "'{'\$'}'"), show(source))
    }

    @Test
    fun `comments are dropped, block comments nest, and lines are counted through them`() {
        val source = "a // b\n/* c /* d */ e\n */ f\n${Q}${Q}${Q}g\nh$Q$Q$Q i"
        val tokens = KotlinTokens.of(source)
        assertEquals(listOf("a", "f", "'g\nh'", "i"), tokens.map(::show))
        assertEquals(listOf(1, 3, 4, 5), tokens.map { it.line })
    }

    @Test
    fun `char literals are one-character strings and backticked names are words`() {
        val source = "'${'$'}' + '${BS}n' + `a b`.c"
        assertEquals(listOf("'\$'", "<+>", "'\n'", "<+>", "a b", "<.>", "c"), show(source))
    }

    @Test
    fun `a backticked name is marked as one, a number or a plain name is not`() {
        val words = KotlinTokens.of("1.`2` + `1` + 1.5 + c").filterIsInstance<Word>()
        assertEquals(
            listOf("1" to false, "2" to true, "1" to true, "1" to false, "5" to false, "c" to false),
            words.map { it.text to it.backticked },
        )
    }

    @Test
    fun `unterminated literals and comments fail with their line`() {
        val bad = listOf("\n${Q}a", "$Q$Q${Q}a", "/* a", "'a", "${Q}a${'$'}{b$Q", "$Q${BS}q$Q", "$Q${BS}u12$Q", "`a")
        assertAll(bad.map { source -> { assertThrows<IllegalArgumentException>(source) { KotlinTokens.of(source) } } })
    }
}
