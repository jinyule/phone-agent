package dev.phoneagent.eval.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [withoutComments] on each kind of comment and on what looks like one but is not. */
class KotlinCodeTest {
    @Test
    fun `comments become one space`() {
        assertCells(
            "a // b\nc" to "a  \nc",
            "a/* b */c" to "a c",
            "a/* b /* c */ d */e" to "a e",
            "a/**/b/*/ c */d" to "a b d",
            "/** KDoc */\nval x = 1" to " \nval x = 1",
            "a /* b" to "a  ",
        )
    }

    @Test
    fun `strings, characters and backticked names hold no comment`() {
        assertCells(
            "^// no /* no^ // yes" to "^// no /* no^  ",
            "^a~^ // no^ // yes" to "^a~^ // no^  ",
            "^~~^ // yes" to "^~~^  ",
            "^~%{ // no^" to "^~%{ // no^",
            "^a // b" to "^a // b",
            "^^^ // no ^ ^^^ // yes" to "^^^ // no ^ ^^^  ",
            "^^^a^^^^ // yes" to "^^^a^^^^  ",
            "'^' // yes ^// no^" to "'^'  ",
            "'~'' // yes" to "'~''  ",
            "`a ^b` // yes" to "`a ^b`  ",
        )
    }

    @Test
    fun `a template is code up to the brace that closes it`() {
        assertCells(
            "^%{ f(/* c */ ^}^) }^ // yes" to "^%{ f(  ^}^) }^  ",
            "^%{ m { it } } // in^" to "^%{ m { it } } // in^",
            "^^^%{ x /* c */ }^^^" to "^^^%{ x   }^^^",
            "^%{x}^ // yes" to "^%{x}^  ",
        )
    }
}

/**
 * Each cell's code without comments, all compared at once. In the cells `^` stands for a double
 * quote, `%` for a dollar sign and `~` for a backslash, which keeps them readable.
 */
private fun assertCells(vararg cells: Pair<String, String>) {
    assertEquals(cells.map { kotlin(it.second) }, cells.map { withoutComments(kotlin(it.first)) })
}

private fun kotlin(cell: String): String = cell.replace('^', '"').replace('%', '$').replace('~', '\\')
