package dev.phoneagent.core.model.chatgpt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/** [CallbackRequest.parse]: what a request head must look like to be read as the callback. */
class CallbackRequestTest {
    private fun parse(vararg lines: String) =
        CallbackRequest.parse(lines.joinToString("\r\n").toByteArray(Charsets.ISO_8859_1), PORT)

    private fun status(vararg lines: String) =
        assertInstanceOf(CallbackRequest.Refused::class.java, parse(*lines)).status

    @Test
    fun `a callback request gives its raw query`() {
        val query =
            assertInstanceOf(
                CallbackRequest.Query::class.java,
                parse("GET /auth/callback?code=a%20b&state=s HTTP/1.1", HOST),
            )
        assertEquals("code=a%20b&state=s", query.query)
        assertInstanceOf(
            CallbackRequest.Query::class.java,
            parse(
                "GET /auth/callback?x=1 HTTP/1.1",
                "user-agent: Mozilla/5.0 (Linux; Android 14)",
                "hOsT:\t127.0.0.1:$PORT  ",
                "Accept: */*",
                "Content-Length: 0",
                "X-Latin1: caf" + Char(0xE9),
                "X-Tab: a\tb",
                "X-Empty:",
            ),
            "names in any case, blanks around and inside values, Content-Length 0, obs-text",
        )
    }

    @Test
    fun `another path is 404`() {
        for (target in listOf(
            "/",
            "/auth/callback/x?a=b",
            "/auth/callbackx?a=b",
            "/callback?a=b",
            "//auth/callback?a=b",
            "/auth/%63allback?a=b",
            "/AUTH/callback?a=b",
        )) {
            assertEquals(NOT_FOUND_STATUS, status("GET $target HTTP/1.1", HOST), target)
        }
    }

    @Test
    fun `a request line that is not GET origin-form HTTP 1 1 is 400`() {
        for (line in listOf(
            "",
            "GET /auth/callback?a=b",
            "GET  /auth/callback?a=b HTTP/1.1",
            "GET /auth/callback?a=b  HTTP/1.1",
            "GET /auth/callback?a=b HTTP/1.1 x",
            "GET /auth/callback?a=b ",
            " /auth/callback?a=b HTTP/1.1",
            "get /auth/callback?a=b HTTP/1.1",
            "POST /auth/callback?a=b HTTP/1.1",
            "HEAD /auth/callback?a=b HTTP/1.1",
            "GET /auth/callback?a=b HTTP/1.0",
            "GET /auth/callback?a=b HTTP/2",
            "GET http://127.0.0.1:$PORT/auth/callback?a=b HTTP/1.1",
            "GET * HTTP/1.1",
            "GET /auth/callback?a=b#f HTTP/1.1",
            "GET /auth/callback HTTP/1.1",
            "GET /auth/callback? HTTP/1.1",
            "GET /auth/callback?a=" + Char(0xE9) + " HTTP/1.1",
            "GET /auth/callback?a=" + Char(0x7F) + " HTTP/1.1",
            "GET\t/auth/callback?a=b HTTP/1.1",
        )) {
            assertEquals(BAD_REQUEST, status(line, HOST), line)
        }
    }

    @Test
    fun `Host must be there once, exactly the loopback address and port`() {
        val line = "GET /auth/callback?a=b HTTP/1.1"
        assertEquals(BAD_REQUEST, status(line), "missing")
        assertEquals(BAD_REQUEST, status(line, HOST, HOST), "twice")
        for (host in listOf(
            "localhost:$PORT",
            "127.0.0.1",
            "127.0.0.1:${PORT + 1}",
            "[::1]:$PORT",
            "127.0.0.01:$PORT",
            "127.0.0.1:$PORT.",
            "",
        )) {
            assertEquals(BAD_REQUEST, status(line, "Host: $host"), host)
        }
    }

    @Test
    fun `a body, chunking or an odd length is 400`() {
        val line = "GET /auth/callback?a=b HTTP/1.1"
        for (field in listOf(
            "Content-Length: 1",
            "Content-Length: 00",
            "Content-Length: x",
            "Transfer-Encoding: chunked",
            "transfer-encoding: identity",
        )) {
            assertEquals(BAD_REQUEST, status(line, HOST, field), field)
        }
        assertEquals(BAD_REQUEST, status(line, HOST, "Content-Length: 0", "Content-Length: 0"), "repeated")
    }

    @Test
    fun `a malformed field line is 400`() {
        val line = "GET /auth/callback?a=b HTTP/1.1"
        for (field in listOf(
            " folded",
            "\tfolded",
            "X-A : b",
            "X A: b",
            ": b",
            "no-colon",
            "X-A: b" + Char(1),
            "X-A: b" + Char(0x7F),
            "X(A): b",
        )) {
            assertEquals(BAD_REQUEST, status(line, HOST, field), field)
        }
    }

    private companion object {
        const val PORT = 54321
        const val HOST = "Host: 127.0.0.1:$PORT"
    }
}
