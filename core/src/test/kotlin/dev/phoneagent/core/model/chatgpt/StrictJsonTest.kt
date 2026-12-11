package dev.phoneagent.core.model.chatgpt

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [strictObject]: what it reads, and each way a text is refused. */
class StrictJsonTest {
    private fun read(text: String) = strictObject(text.toByteArray(Charsets.UTF_8))

    private fun nested(depth: Int) = "{\"a\":".repeat(depth - 1) + "{}" + "}".repeat(depth - 1)

    @Test
    fun `an object reads as kotlinx would read it`() {
        val json =
            checkNotNull(
                read(
                    " \t\r\n{\"s\":\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\\ud83d\\ude00\"," +
                        "\"n\":[0,-1,2.5,-0.5e10,1E+2,3e-1,12],\"t\":true," +
                        "\"f\":false,\"z\":null,\"o\":{},\"e\":[],\"\":1,\"x\":{\"s\":\"a\"}} ",
                ),
            )
        assertEquals("a\"\\/" + "\b\u000C\n\r\t" + "é" + "\uD83D\uDE00", json["s"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("0", "-1", "2.5", "-0.5e10", "1E+2", "3e-1", "12"),
            json["n"]?.jsonArray?.map {
                it.jsonPrimitive.content
            },
        )
        assertEquals(JsonPrimitive(true), json["t"])
        assertEquals(
            "a",
            json["x"]
                ?.jsonObject
                ?.get("s")
                ?.jsonPrimitive
                ?.content,
        )
        assertNotNull(read("{}"))
        assertNotNull(read("{\"a\":[[],[1,{}]]}"))
        assertNotNull(read("{\"raw\":\"" + Char(0x7F) + "é\"}"), "DEL and non-ASCII as they are")
    }

    @Test
    fun `nesting may go 16 deep, not 17`() {
        assertNotNull(read(nested(MAX_JSON_DEPTH)))
        assertNull(read(nested(MAX_JSON_DEPTH + 1)))
        assertNull(read("{\"a\":" + "[".repeat(MAX_JSON_DEPTH) + "]".repeat(MAX_JSON_DEPTH) + "}"))
        assertNull(read("{\"a\":" + "[".repeat(30_000) + "]".repeat(30_000) + "}"), "no stack overflow")
    }

    @Test
    fun `an object may take 64 KiB, counted before decoding, no more`() {
        val frame = "{\"k\":\"\"}"
        val ascii = "{\"k\":\"" + "x".repeat(MAX_JSON_BYTES - frame.length) + "\"}"
        assertEquals(MAX_JSON_BYTES, ascii.toByteArray(Charsets.UTF_8).size)
        assertNotNull(read(ascii))
        assertNull(read(ascii.replaceFirst("x", "xx")), "one byte more")
        val twoByte = "{\"k\":\"" + "é".repeat((MAX_JSON_BYTES - frame.length) / 2) + "\"}"
        assertEquals(MAX_JSON_BYTES, twoByte.toByteArray(Charsets.UTF_8).size)
        assertNotNull(read(twoByte))
        assertNull(read(twoByte.replaceFirst("é", "éx")), "bytes are counted, not characters")
        assertTrue(listOf(MAX_AUTH_BODY, MAX_SESSION_RECORD_BYTES).all { it <= MAX_JSON_BYTES }, "bodies and records")
    }

    @Test
    fun `a name twice is refused at any depth, after unescaping`() {
        for (text in listOf(
            """{"a":1,"a":2}""",
            """{"a":1,"\u0061":2}""",
            """{"o":{"k":1,"k":1}}""",
            """{"l":[{"k":1,"k":2}]}""",
        )) {
            assertNull(read(text), text)
        }
        assertNotNull(read("""{"a":{"a":{"a":1}},"b":[{"a":1},{"a":2}]}"""), "the same name in different objects")
    }

    @Test
    fun `an escape takes ASCII hex digits only`() {
        val bs = '\\'
        val arabicIndic = String(charArrayOf(Char(0x0660), Char(0x0660), Char(0x0666), Char(0x0661)))
        val fullwidthA = "006" + Char(0xFF21)
        for (digits in listOf(arabicIndic, fullwidthA)) {
            assertFalse(StrictJson("{\"k\":\"" + bs + "u" + digits + "\"}").valid(), digits)
            assertFalse(StrictJson("{\"" + bs + "u" + digits + "\":1,\"a\":2}").valid(), "$digits as a name")
        }
        assertTrue(StrictJson("{\"k\":\"" + bs + "u004a" + bs + "u004B\"}").valid(), "either case")
    }

    @Test
    fun `a hex digit is ASCII 0-9, a-f or A-F`() {
        val wrong =
            (0..0xFFFF).map { Char(it) }.filter { c ->
                val expected = if (c.code < 0x80) "0123456789abcdef".indexOf(c.lowercaseChar()) else -1
                asciiHexDigit(c) != expected
            }
        assertEquals(emptyList<Char>(), wrong)
    }

    @Test
    fun `anything but one strict object is refused`() {
        val texts =
            listOf(
                "",
                " ",
                "[]",
                "\"s\"",
                "1",
                "null",
                "\uFEFF{}",
                "{} x",
                "{}{}",
                "{",
                "{\"a\"}",
                "{\"a\" 1}",
                "{\"a\":}",
                "{\"a\":1,}",
                "{,\"a\":1}",
                "{\"a\":1 \"b\":2}",
                "{a:1}",
                "{'a':1}",
                "{\"a\":'x'}",
                "{\"a\":[1,]}",
                "{\"a\":[,1]}",
                "{\"a\":[1 2]}",
                "{\"a\":[1}",
                "{\"a\":[",
                "{\"a\":1 /* c */}",
                "{\"a\":1}\u00A0",
                "{\"a\":1\u000B}",
            )
        assertEquals(emptyList<String>(), texts.filter { read(it) != null })
    }

    @Test
    fun `a number, literal or string out of RFC 8259 is refused`() {
        val texts =
            listOf(
                "{\"a\":NaN}",
                "{\"a\":Infinity}",
                "{\"a\":-Infinity}",
                "{\"a\":01}",
                "{\"a\":-}",
                "{\"a\":",
                "{\"a\":1",
                "{\"a\":-",
                "{\"a\":1.}",
                "{\"a\":.5}",
                "{\"a\":1e}",
                "{\"a\":1e+}",
                "{\"a\":1e",
                "{\"a\":1E",
                "{\"a\":+1}",
                "{\"a\":0x1}",
                "{\"a\":tru}",
                "{\"a\":nul}",
                "{\"a\":True}",
                "{\"a\":\"x}",
                "{\"a\":\"x\\\"}",
                "{\"a\":\"\\x\"}",
                "{\"a\":\"\\u12\"}",
                "{\"a\":\"\\u12g4\"}",
                "{\"a\":\"\\ud800\"}",
                "{\"a\":\"\\ud800x\"}",
                "{\"a\":\"\\ud800\\n\"}",
                "{\"a\":\"\\ud800\\u0041\"}",
                "{\"a\":\"\\udc00\"}",
                "{\"a\":\"x" + Char(0) + "\"}",
                "{\"a\":\"x\ny\"}",
                "{\"a\":\"x\ty\"}",
            )
        assertEquals(emptyList<String>(), texts.filter { read(it) != null })
    }

    @Test
    fun `bytes that are not UTF-8 are refused`() {
        for (bytes in listOf(
            byteArrayOf(0x7B, 0x22, 0x61, 0x22, 0x3A, 0x22, 0xFF.toByte(), 0x22, 0x7D),
            byteArrayOf(0x7B, 0x22, 0x61, 0x22, 0x3A, 0x22, 0xC0.toByte(), 0xAF.toByte(), 0x22, 0x7D),
            byteArrayOf(0x7B, 0x22, 0x61, 0x22, 0x3A, 0x22, 0xED.toByte(), 0xA0.toByte(), 0x80.toByte(), 0x22, 0x7D),
            byteArrayOf(0x7B, 0x22, 0x61, 0x22, 0x3A, 0x22, 0xE2.toByte(), 0x82.toByte()),
        )) {
            assertNull(strictObject(bytes), bytes.contentToString())
        }
        assertEquals("€", strictUtf8(byteArrayOf(0xE2.toByte(), 0x82.toByte(), 0xAC.toByte())))
        assertNull(strictUtf8(byteArrayOf(0xE2.toByte(), 0x82.toByte())))
    }

    @Test
    fun `a JSON string's content, and nothing for anything else`() {
        val json = checkNotNull(read("""{"s":"x","n":1,"b":true,"z":null,"o":{},"l":[]}"""))
        assertEquals("x", jsonString(json["s"]))
        for (name in listOf("n", "b", "z", "o", "l", "missing")) assertNull(jsonString(json[name]), name)
    }

    @Test
    fun `a JSON integer's value, and nothing for a fraction, an exponent, a string or too many digits`() {
        val json =
            checkNotNull(
                read(
                    """{"zero":0,"neg":-12,"max":9223372036854775807,"over":9223372036854775808,""" +
                        """"fraction":1.0,"exp":1e3,"string":"1","bool":true,"null":null,"o":{}}""",
                ),
            )
        val names = listOf("zero", "neg", "max", "over", "fraction", "exp", "string", "bool", "null", "o", "missing")
        val seen = names.map { jsonInteger(json[it]) }
        assertEquals(listOf(0L, -12L, Long.MAX_VALUE, null, null, null, null, null, null, null, null), seen)
    }
}
