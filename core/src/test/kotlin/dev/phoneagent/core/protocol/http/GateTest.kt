package dev.phoneagent.core.protocol.http

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** The checks before a body is read, in their order (design §5.3–5.5, D15–D17). */
class GateTest {
    private val time = TestTimeSource()
    private val limiter = AuthLimiter(time)
    private val verified = mutableListOf<String>()
    private val digest = TokenDigest(TokenDigest.digestOf(Http.TOKEN))
    private val gate =
        Gate(ToolServerConfig(), { token ->
            verified += token
            digest.verify(token)
        }, limiter)

    private val port = Http.PORT
    private val good: List<Pair<String, String>> = Http.BASE + ("Content-Length" to "2")

    private fun admit(
        headers: List<Pair<String, String>> = good,
        method: String = "POST",
        target: String = "/mcp",
    ): Admission {
        val text = Http.head(headers, method, target)
        return gate.admit(HttpHead.parse(text.removeSuffix("\r\n\r\n").toByteArray()) as HttpHead)
    }

    private fun status(admission: Admission): Int = (admission as Refusal).status

    private fun replaced(
        name: String,
        value: String?,
    ): List<Pair<String, String>> = good.filterNot { it.first == name } + listOfNotNull(value?.let { name to it })

    @Test
    fun `a request with everything right goes on with its length`() {
        assertEquals(2, (admit() as Admitted).length)
        assertEquals(listOf(Http.TOKEN), verified)
    }

    @Test
    fun `the host must be this server, exactly once`() {
        assertEquals(BAD_REQUEST, status(admit(replaced("Host", null))))
        assertEquals(BAD_REQUEST, status(admit(good + ("Host" to "127.0.0.1:$port"))))
        val others =
            listOf("127.0.0.1:${port + 1}", "127.0.0.1", "evil.example:$port", "127.0.0.2:$port", "[::1]:$port")
        for (host in others) {
            assertEquals(FORBIDDEN, status(admit(replaced("Host", host))), host)
        }
        for (host in listOf("localhost:$port", "LocalHost:$port", "127.0.0.1:$port")) {
            assertTrue(admit(replaced("Host", host)) is Admitted, host)
        }
        assertTrue(verified.size == 3, "a wrong host never reaches the token")
    }

    @Test
    fun `an origin, when there is one, must be this server over http`() {
        for (origin in listOf("http://localhost:$port", "HTTP://127.0.0.1:$port")) {
            assertTrue(admit(good + ("Origin" to origin)) is Admitted, origin)
        }
        val refused =
            listOf(
                "https://localhost:$port",
                "http://localhost:3000",
                "http://evil.example",
                "null",
                "http://127.0.0.1",
            )
        for (origin in refused) assertEquals(FORBIDDEN, status(admit(good + ("Origin" to origin))), origin)
        val twice = good + ("Origin" to "http://localhost:$port") + ("Origin" to "http://localhost:$port")
        assertEquals(FORBIDDEN, status(admit(twice)))
        assertEquals(2, verified.size, "a wrong origin never reaches the token")
    }

    @Test
    fun `the token must be one well-formed bearer token the verifier accepts`() {
        val wrong = "B" + Http.TOKEN.drop(1)
        val bad =
            listOf(
                null,
                "Basic ${Http.TOKEN}",
                "Bearer",
                "Bearer ",
                "Bearer  ${Http.TOKEN}",
                "Bearer ${Http.TOKEN.dropLast(1)}",
                "Bearer ${Http.TOKEN}A",
                "Bearer ${Http.TOKEN.dropLast(1)}=",
                "Bearer ${Http.TOKEN.dropLast(1)}+",
                "Bearer ${Http.TOKEN.dropLast(1)}/",
                "Bearer $wrong",
            )
        for (value in bad) {
            time += 61.seconds // each failure on its own, never enough to block
            val refusal = admit(replaced("Authorization", value)) as Refusal
            assertEquals(UNAUTHORIZED, refusal.status, value)
            assertEquals(listOf("WWW-Authenticate" to "Bearer"), refusal.headers.toList())
        }
        assertEquals(listOf(wrong), verified, "only a well-formed token is verified")
        assertEquals(UNAUTHORIZED, status(admit(good + ("Authorization" to "Bearer ${Http.TOKEN}"))), "twice")
        assertTrue(
            admit(replaced("Authorization", "bearer ${Http.TOKEN}")) is Admitted,
            "the scheme is case-insensitive",
        )
        val alphabet = "AZaz09-_" + "A".repeat(TokenDigest.TOKEN_LENGTH - 8)
        assertTrue(TokenDigest.wellFormed(alphabet))
        for (c in ".~:[`{") assertFalse(TokenDigest.wellFormed(alphabet.dropLast(1) + c), "$c")
    }

    @Test
    fun `a token is compared by its whole digest`() {
        val digestOf = TokenDigest.digestOf(Http.TOKEN)
        val random = Random(7)
        val alphabet = ('A'..'Z') + ('a'..'z') + ('0'..'9') + '-' + '_'
        val near =
            generateSequence { String(CharArray(TokenDigest.TOKEN_LENGTH) { alphabet.random(random) }) }
                .first {
                    val d = TokenDigest.digestOf(it)
                    d[0] == digestOf[0] && d[1] == digestOf[1]
                }
        assertFalse(digest.verify(near), "the first two bytes of the digest alike")
        assertFalse(digest.verify(Http.TOKEN.dropLast(1) + "B"), "the token alike but its last character")
        assertTrue(digest.verify(Http.TOKEN))
        for (i in 0 until digestOf.size) {
            val other = digestOf.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFalse(TokenDigest(other).verify(Http.TOKEN), "a digest that differs in byte $i only")
        }
        assertThrows<IllegalArgumentException> { TokenDigest(ByteArray(31)) }
        val source = TokenDigest.digestOf(Http.TOKEN)
        val kept = TokenDigest(source)
        source.fill(0)
        assertTrue(kept.verify(Http.TOKEN), "the digest is copied")
    }

    @Test
    fun `ten failures within a minute refuse everything for a minute, the right token included`() {
        val wrong = replaced("Authorization", "Bearer x")
        repeat(ToolServerConfig.AUTH_FAILURES - 1) { assertEquals(UNAUTHORIZED, status(admit(wrong))) }
        assertTrue(admit() is Admitted)
        assertEquals(UNAUTHORIZED, status(admit(wrong)))
        val blocked = admit() as Refusal
        assertEquals(TOO_MANY_REQUESTS, blocked.status)
        assertEquals(listOf("Retry-After" to "60"), blocked.headers.toList())
        time += 59.seconds
        assertEquals(TOO_MANY_REQUESTS, status(admit()))
        time += 1.seconds
        assertTrue(admit() is Admitted, "the block is over")
        assertEquals(UNAUTHORIZED, status(admit(wrong)), "and the count starts again")
        assertTrue(admit() is Admitted)
    }

    @Test
    fun `a request without credentials is refused but not counted, so it cannot lock the computer out`() {
        val bare = replaced("Authorization", null)
        repeat(ToolServerConfig.AUTH_FAILURES) {
            assertEquals(UNAUTHORIZED, status(admit(bare, method = "GET")), "an <img> or a prefetch")
            assertEquals(UNAUTHORIZED, status(admit(bare)))
        }
        assertTrue(admit() is Admitted, "the right token after ${2 * ToolServerConfig.AUTH_FAILURES} bare requests")
        val empty = replaced("Authorization", "")
        repeat(ToolServerConfig.AUTH_FAILURES) { assertEquals(UNAUTHORIZED, status(admit(empty))) }
        assertEquals(TOO_MANY_REQUESTS, status(admit()), "an Authorization header sent, even empty, counts")
    }

    @Test
    fun `failures older than the window do not count`() {
        val wrong = replaced("Authorization", "Bearer x")
        repeat(ToolServerConfig.AUTH_FAILURES - 1) { admit(wrong) }
        time += 60.seconds
        admit(wrong)
        assertTrue(admit() is Admitted, "nine of the ten are older than a minute")
        time += 59_999.milliseconds
        repeat(ToolServerConfig.AUTH_FAILURES - 2) { admit(wrong) }
        assertTrue(admit() is Admitted, "nine within the window")
        admit(wrong)
        assertEquals(TOO_MANY_REQUESTS, status(admit()))
    }

    @Test
    fun `then the path, then the method`() {
        for (target in listOf(
            "/",
            "/mcp/",
            "/mcp?x=1",
            "/MCP",
            "*",
        )) {
            assertEquals(NOT_FOUND, status(admit(target = target)), target)
        }
        val refusal = admit(method = "GET") as Refusal
        assertEquals(METHOD_NOT_ALLOWED, refusal.status)
        assertEquals(listOf("Allow" to "POST"), refusal.headers.toList())
        for (method in listOf(
            "DELETE",
            "OPTIONS",
            "post",
        )) {
            assertEquals(METHOD_NOT_ALLOWED, status(admit(method = method)))
        }
        assertEquals(NOT_FOUND, status(admit(method = "GET", target = "/")), "the path first")
        assertEquals(UNAUTHORIZED, status(admit(replaced("Authorization", null), "GET", "/")), "the token before both")
    }

    @Test
    fun `then the content type`() {
        for (type in listOf(null, "text/plain", "application/jsonx", "application/json-seq", "")) {
            assertEquals(UNSUPPORTED_MEDIA_TYPE, status(admit(replaced("Content-Type", type))), type)
        }
        for (type in listOf("application/json; charset=utf-8", "Application/JSON", "application/json ;x=y")) {
            assertTrue(admit(replaced("Content-Type", type)) is Admitted, type)
        }
    }

    @Test
    fun `then the framing, by Content-Length only`() {
        val noLength = replaced("Content-Length", null)
        assertEquals(LENGTH_REQUIRED, status(admit(noLength)))
        assertEquals(LENGTH_REQUIRED, status(admit(noLength + ("Transfer-Encoding" to "chunked"))))
        assertEquals(BAD_REQUEST, status(admit(good + ("Transfer-Encoding" to "chunked"))), "both")
        assertEquals(BAD_REQUEST, status(admit(good + ("Content-Length" to "2"))), "twice, alike")
        assertEquals(BAD_REQUEST, status(admit(good + ("Content-Length" to "3"))), "twice, in conflict")
        for (value in listOf("2, 2", "-1", "+2", "", "0x10", "1e3", "2 2")) {
            assertEquals(BAD_REQUEST, status(admit(replaced("Content-Length", value))), value)
        }
        val max = ToolServerConfig().maxBodyBytes
        assertEquals(max, (admit(replaced("Content-Length", "$max")) as Admitted).length)
        assertEquals(CONTENT_TOO_LARGE, status(admit(replaced("Content-Length", "${max + 1}"))))
        for (huge in listOf("9".repeat(19), "9".repeat(40), "${Long.MAX_VALUE}", "1" + "0".repeat(18))) {
            assertEquals(CONTENT_TOO_LARGE, status(admit(replaced("Content-Length", huge))), huge)
        }
        assertEquals(5, (admit(replaced("Content-Length", "0".repeat(30) + "5")) as Admitted).length, "leading zeros")
        assertEquals(0, (admit(replaced("Content-Length", "0")) as Admitted).length)
    }
}
