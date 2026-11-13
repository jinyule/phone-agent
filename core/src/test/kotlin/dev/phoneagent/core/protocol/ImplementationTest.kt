package dev.phoneagent.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ImplementationTest {
    @Test
    fun `a client's self-description is read when it has a string name`() {
        assertEquals(
            Implementation("cli", "2.0"),
            Implementation.ofClient(json("""{"name":"cli","version":"2.0","title":"x"}""")),
        )
        assertEquals(Implementation("cli", ""), Implementation.ofClient(json("""{"name":"cli"}""")))
        assertEquals(Implementation("cli", ""), Implementation.ofClient(json("""{"name":"cli","version":3}""")))
    }

    @Test
    fun `anything else is no description`() {
        for (text in listOf("""{"version":"1"}""", """{"name":1}""", """"cli"""", "[]")) {
            assertEquals(null, Implementation.ofClient(json(text)), text)
        }
        assertEquals(null, Implementation.ofClient(null))
    }

    @Test
    fun `control and format characters are dropped`() {
        val name = "evil" + Char(0x202E) + "txt\n" + Char(0x7) + "名"
        val info =
            buildJsonObject {
                put("name", name)
                put("version", "1\r\n2")
            }
        assertEquals(Implementation("eviltxt名", "12"), Implementation.ofClient(info))
    }

    @Test
    fun `long fields are cut without splitting a surrogate pair`() {
        val max = Implementation.MAX_LENGTH
        assertEquals("a".repeat(max), cleaned("a".repeat(max)))
        assertEquals("a".repeat(max), cleaned("a".repeat(max + 10)))
        val emoji = "😀"
        // The cut would keep only the high surrogate of the last character: it goes too.
        assertEquals("a".repeat(max - 1), cleaned("a".repeat(max - 1) + emoji))
        assertEquals("a".repeat(max - 2) + emoji, cleaned("a".repeat(max - 2) + emoji + "b"))
    }

    @Test
    fun `the JSON form`() {
        assertEquals(json("""{"name":"n","version":"v"}"""), Implementation("n", "v").toJson())
    }

    private fun cleaned(name: String): String =
        Implementation
            .ofClient(
                buildJsonObject {
                    put("name", JsonPrimitive(name))
                },
            )!!
            .name

    private fun json(text: String) = Json.parseToJsonElement(text)
}
