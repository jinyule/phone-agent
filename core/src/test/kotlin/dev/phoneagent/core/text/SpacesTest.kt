package dev.phoneagent.core.text

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SpacesTest {
    /** Every char of the Basic Multilingual Plane; whitespace has no code point above it. */
    private val chars = (Char.MIN_VALUE..Char.MAX_VALUE).toList()

    @Test
    fun `the Unicode spaces are the White_Space property, all 25`() {
        val whiteSpace = Regex("\\p{IsWhite_Space}")
        val expected = chars.filter { whiteSpace.matches(it.toString()) }
        assertEquals(25, expected.size)
        assertEquals(expected, chars.filter { it in UNICODE_SPACES })
        assertEquals(UNICODE_SPACES.length, UNICODE_SPACES.toSet().size, "each once")
        assertEquals(expected, chars.filter { it.isUnicodeSpace() })
    }

    @Test
    fun `the ASCII spaces are what the JVM's backslash-s is`() {
        val jvmSpace = Regex("\\s")
        assertEquals(chars.filter { jvmSpace.matches(it.toString()) }, chars.filter { it in ASCII_SPACES }.sorted())
        assertEquals(6, ASCII_SPACES.length)
    }

    @Test
    fun `NEXT LINE is the one White_Space the Kotlin check misses`() {
        assertEquals(listOf(Char(0x85)), UNICODE_SPACES.filterNot(Char::isWhitespace).toList())
    }
}
