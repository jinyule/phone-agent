package dev.phoneagent.core.protocol

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class JsonShapeTest {
    @Test
    fun `depth counts objects and arrays alike, up to the limit`() {
        assertNotNull(JsonShape.scan("[[{}]]", maxDepth = 3))
        assertNull(JsonShape.scan("[[{}]]", maxDepth = 2))
        assertNull(JsonShape.scan("{\"a\":{\"b\":[1]}}", maxDepth = 2))
        assertNotNull(JsonShape.scan("[][][]", maxDepth = 1), "closed containers no longer count")
        assertNotNull(JsonShape.scan("1", maxDepth = 0))
    }

    @Test
    fun `brackets, braces and colons inside strings do not count`() {
        val text = """{"a":"{[[[:","b\"{":"\\","c":"]}"}"""
        assertNotNull(JsonShape.scan(text, maxDepth = 1))
        assertEquals(true, matches(text))
    }

    @Test
    fun `an object keeps all its members unless the text repeats a key`() {
        assertEquals(true, matches("""{"a":1,"b":{"c":[{"d":2},{}]},"e":[]}"""))
        assertEquals(false, matches("""{"a":1,"a":2}"""))
        assertEquals(false, matches("""{"a":{"x":1,"x":1}}"""))
        assertEquals(false, matches("""[{"x":1},{"y":1,"y":2}]"""))
        assertEquals(false, matches("""{"a":{"b":1},"a":2,"c":{"d":3}}"""))
        // Equal after unescaping (a JSON unicode escape of "a"): the parser sees one key.
        val escapedA = "\\" + "u0061"
        assertEquals(false, matches("""{"a":1,"$escapedA":2}"""))
    }

    @Test
    fun `an unterminated string ends the scan`() {
        assertNotNull(JsonShape.scan("[\"abc", maxDepth = 1))
        assertNotNull(JsonShape.scan("[\"ab\\", maxDepth = 1))
        assertNull(JsonShape.scan("[\"a\"[", maxDepth = 1))
    }

    @Test
    fun `stray closers and colons outside an object are ignored by the scan`() {
        assertNotNull(JsonShape.scan("}]:", maxDepth = 1))
        assertNotNull(JsonShape.scan("[1:2]", maxDepth = 1))
    }

    private fun matches(text: String): Boolean =
        JsonShape.scan(text, maxDepth = 64)!!.matches(Json.parseToJsonElement(text))
}
