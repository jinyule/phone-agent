package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.JsonRpc
import dev.phoneagent.core.protocol.JsonRpcError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The request head parser: strict RFC 9112, everything else refused (D15). */
class HttpHeadTest {
    private fun parse(text: String): HeadParse = HttpHead.parse(text.toByteArray(Charsets.ISO_8859_1))

    private fun parse(bytes: ByteArray): HeadParse = HttpHead.parse(bytes)

    private fun status(text: String): Int? = (parse(text) as? Refusal)?.status

    private fun head(text: String): HttpHead = parse(text) as HttpHead

    @Test
    fun `a head is its request line and its fields, names lowercased, values without blanks around`() {
        val head = head("POST /mcp HTTP/1.1\r\nHost:  127.0.0.1:47311 \t\r\nX-Two: a\r\nx-two: b \r\nEmpty:")
        assertEquals("POST", head.method)
        assertEquals("/mcp", head.target)
        assertEquals(listOf("127.0.0.1:47311"), head.values("host"))
        assertEquals(listOf("a", "b"), head.values("x-two"))
        assertEquals("a, b", head.joined("x-two"))
        assertEquals("", head.joined("empty"))
        assertNull(head.joined("absent"))
        assertEquals(emptyList<String>(), head.values("absent"))
        assertEquals(listOf("a\tb c"), head("GET / HTTP/1.1\r\nV: a\tb c").values("v"), "inner blanks stay")
    }

    @Test
    fun `a request line that is not three parts, a token, a visible target and HTTP-1·1 is refused`() {
        for (line in listOf(
            "",
            "POST /mcp",
            "POST /mcp HTTP/1.1 x",
            "POST  /mcp HTTP/1.1",
            "POST /mcp  HTTP/1.1",
            "POST  HTTP/1.1",
        )) {
            assertEquals(BAD_REQUEST, status("$line\r\nHost: h"), line)
        }
        assertEquals(BAD_REQUEST, status("PO(ST /mcp HTTP/1.1"), "not a token")
        assertEquals(BAD_REQUEST, status("POäST /mcp HTTP/1.1"), "not ASCII")
        assertEquals(BAD_REQUEST, status("POST /mäcp HTTP/1.1"), "not visible")
        assertEquals(BAD_REQUEST, status("POST /m\u007fcp HTTP/1.1"), "DEL")
        assertEquals(BAD_REQUEST, status("POST /mcp HTTPS/1.1"))
        assertEquals(VERSION_NOT_SUPPORTED, status("POST /mcp HTTP/1.0"))
        assertEquals(VERSION_NOT_SUPPORTED, status("POST /mcp HTTP/2"))
        assertEquals(BAD_REQUEST, status("POST /mcp http/1.1"), "the version is case-sensitive")
    }

    @Test
    fun `a field line must be a token name right before its colon and a value of visible ASCII and blanks`() {
        val bad =
            listOf(
                " Host: h" to "folded (obs-fold) after the request line",
                "Host: h\r\n continued" to "folded continuation",
                "Host : h" to "blank before the colon",
                "Host" to "no colon",
                ": h" to "no name",
                "Ho(st: h" to "not a token",
                "Host: a\u0001b" to "control character",
                "Host: a\u007fb" to "DEL",
                "Host: café" to "not ASCII",
                "Naïve: h" to "a name not ASCII",
            )
        for ((line, why) in bad) assertEquals(BAD_REQUEST, status("POST /mcp HTTP/1.1\r\n$line"), why)
        val utf8 = "POST /mcp HTTP/1.1\r\nX: 名字".toByteArray(Charsets.UTF_8)
        assertEquals(BAD_REQUEST, (parse(utf8) as Refusal).status, "UTF-8 bytes in a value")
    }

    @Test
    fun `only a value with a character no header may hold is refused with a HeaderMismatch body`() {
        val values =
            listOf(
                "Mcp-Name: phone" + Char(1) + "_tap",
                "X-A: caf" + Char(0xE9),
                "X-A: a" + Char(0x7F) + "b",
            )
        for (line in values) assertEquals(INVALID_VALUE, parse("POST /mcp HTTP/1.1\r\n$line"), line)
        val utf8 = ("POST /mcp HTTP/1.1\r\nX: caf" + Char(0xE9)).toByteArray(Charsets.UTF_8)
        assertEquals(INVALID_VALUE, parse(utf8), "UTF-8 bytes in a value")
        val message = "Header mismatch: a header value has a character no header may hold"
        val error = JsonRpcError(JsonRpcError.HEADER_MISMATCH, message)
        assertEquals(JsonRpc.error(null, error), INVALID_VALUE.json)
        assertEquals(BAD_REQUEST, INVALID_VALUE.status)

        val malformed = listOf(" Host: h", "Host : h", ": h", "Ho(st: h", "Na" + Char(0xEF) + "ve: h")
        for (line in malformed) {
            val refusal = parse("POST /mcp HTTP/1.1\r\n$line") as Refusal
            assertEquals(BAD_REQUEST, refusal.status, line)
            assertNull(refusal.json, "a malformed line, not a value: no body")
        }
        assertNull((parse("POST /m" + Char(0xE4) + "cp HTTP/1.1") as Refusal).json, "the request line: no body")
    }

    @Test
    fun `every tchar makes a name, nothing else does`() {
        val name = "!#$%&'*+-.^_`|~09azAZ"
        assertEquals(listOf("v"), head("POST /mcp HTTP/1.1\r\n$name: v").values(name.lowercase()))
        for (c in "\"(),/;<=>?@[\\]{}") {
            assertEquals(BAD_REQUEST, status("POST /mcp HTTP/1.1\r\nA${c}B: v"), "$c")
        }
    }

    @Test
    fun `at most the configured number of field lines`() {
        val most = (1..ToolServerConfig.MAX_HEADERS).joinToString("") { "\r\nX$it: v" }
        val full = head("POST /mcp HTTP/1.1$most")
        assertEquals(
            ToolServerConfig.MAX_HEADERS,
            (1..ToolServerConfig.MAX_HEADERS).count {
                full.values("x$it") ==
                    listOf("v")
            },
        )
        assertEquals(HEADERS_TOO_LARGE, status("POST /mcp HTTP/1.1$most\r\nOne: more"))
    }
}
