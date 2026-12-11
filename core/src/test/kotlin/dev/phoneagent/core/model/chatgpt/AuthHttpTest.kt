package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [AuthHttp] against a local server: each form goes out at most once (no follow-up, redirect or
 * retry resends it), a GET follows a 503 `Retry-After: 0` once and nothing else, "not sent" only
 * when nothing went out, every call on its own connection, and bodies are bounded.
 */
@Suppress("InjectDispatcher") // Real sockets: blocking OkHttp calls need the I/O dispatcher production uses.
class AuthHttpTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val http = AuthHttp(Dispatchers.IO)

    @AfterEach
    fun closeServer() = server.close()

    private val url: HttpUrl get() = "http://127.0.0.1:${server.port}/api/accounts/oauth/token".toHttpUrl()

    private fun post(client: AuthHttp = http) =
        runBlocking {
            withTimeout(30.seconds) {
                client.post(
                    url,
                    listOf(
                        "grant_type" to "refresh_token",
                        "refresh_token" to "rt a+b/é",
                    ),
                )
            }
        }

    private fun answered(posted: Posted) = assertInstanceOf(Posted.Answered::class.java, posted)

    @Test
    fun `a form goes out once, encoded, and its answer comes back whole`() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(400)
                .addHeader("Retry-After", "7")
                .body("""{"error":"x"}""")
                .build(),
        )
        val answer = answered(post())
        assertEquals(400, answer.status)
        assertEquals("7", answer.retryAfter)
        assertEquals("""{"error":"x"}""", answer.body?.toString(Charsets.UTF_8))
        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("POST", request.method)
        assertEquals("/api/accounts/oauth/token", request.url.encodedPath)
        assertEquals("application/x-www-form-urlencoded", request.headers["Content-Type"])
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("grant_type=refresh_token&refresh_token=rt+a%2Bb%2F%C3%A9", request.body?.utf8())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a 503 asking for an immediate retry is not resent`() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .addHeader("Retry-After", "0")
                .build(),
        )
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("{}")
                .build(),
        )
        val answer = answered(post())
        assertEquals(503, answer.status)
        assertEquals("0", answer.retryAfter)
        assertEquals(1, server.requestCount, "exactly one POST")
    }

    @Test
    fun `a form is not resent after a 408`() {
        server.enqueue(MockResponse.Builder().code(408).build())
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertEquals(408, answered(post()).status)
        assertEquals(1, server.requestCount, "exactly one POST")
    }

    @Test
    fun `a GET is not resent after a 408`() {
        server.enqueue(MockResponse.Builder().code(408).build())
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertNull(runBlocking { withTimeout(30.seconds) { http.get(url) } })
        assertEquals(1, server.requestCount, "exactly one GET")
    }

    @Test
    fun `a GET follows a 503 asking for an immediate retry, once`() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .addHeader("Retry-After", "0")
                .build(),
        )
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertEquals("{}", runBlocking { withTimeout(30.seconds) { http.get(url) } }?.toString(Charsets.UTF_8))
        assertEquals(2, server.requestCount)
        repeat(2) {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(503)
                    .addHeader("Retry-After", "0")
                    .build(),
            )
        }
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertNull(runBlocking { withTimeout(30.seconds) { http.get(url) } }, "not followed a second time")
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `redirects are not followed, whatever their code`() {
        val codes = listOf(301, 302, 303, 307, 308)
        for ((sent, code) in codes.withIndex()) {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(code)
                    .addHeader("Location", "/elsewhere")
                    .build(),
            )
            assertEquals(code, answered(post()).status)
            assertEquals(sent + 1, server.requestCount, "$code was followed")
        }
        repeat(codes.size) {
            assertEquals("/api/accounts/oauth/token", server.takeRequest(5, TimeUnit.SECONDS)?.url?.encodedPath)
        }
    }

    @Test
    fun `nothing reaching the server is not sent`() {
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val posted =
            runBlocking {
                withTimeout(30.seconds) { http.post("http://127.0.0.1:$closed/x".toHttpUrl(), listOf("a" to "b")) }
            }
        assertSame(Posted.NotSent, posted)
    }

    @Test
    fun `a connection cut after the request is unanswered, not retried`() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("{}")
                .build(),
        )
        assertSame(Posted.Unanswered, post())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a body cut short is unanswered`() {
        server.enqueue(
            MockResponse
                .Builder()
                .body(Buffer().writeUtf8("x".repeat(4096)))
                .onResponseBody(SocketEffect.ShutdownConnection)
                .build(),
        )
        assertSame(Posted.Unanswered, post())
    }

    @Test
    fun `a call past its limit is unanswered once sent`() {
        server.enqueue(
            MockResponse
                .Builder()
                .headersDelay(5, TimeUnit.SECONDS)
                .body("{}")
                .build(),
        )
        val started = TimeSource.Monotonic.markNow()
        assertSame(Posted.Unanswered, post(AuthHttp(Dispatchers.IO, AuthLimits(call = 300.milliseconds))))
        assertTrue(started.elapsedNow() < 4.seconds, "cut at the limit")
    }

    @Test
    fun `the call limit is checked in the whole milliseconds OkHttp gets`() {
        assertEquals(30.seconds, AuthLimits().call)
        assertEquals(1.milliseconds, AuthLimits(call = 1.milliseconds).call)
        assertEquals(10.minutes, AuthLimits(call = 10.minutes).call)
        for (bad in listOf(0.seconds, 500.microseconds, (-1).seconds, 10.minutes + 1.milliseconds, Duration.INFINITE)) {
            assertThrows<IllegalArgumentException>("$bad") { AuthLimits(call = bad) }
        }
    }

    @Test
    fun `a body up to 64 KiB is read, a longer one is not`() {
        val most = ByteArray(MAX_AUTH_BODY) { 'a'.code.toByte() }
        server.enqueue(MockResponse.Builder().body(Buffer().write(most)).build())
        server.enqueue(MockResponse.Builder().body(Buffer().write(most + 'a'.code.toByte())).build())
        assertArrayEquals(most, answered(post()).body)
        val over = answered(post())
        assertEquals(200, over.status)
        assertNull(over.body)
    }

    @Test
    fun `every call opens its own connection`() {
        repeat(4) { server.enqueue(MockResponse.Builder().body("{}").build()) }
        answered(post())
        answered(post())
        runBlocking { withTimeout(30.seconds) { repeat(2) { http.get(url) } } }
        val connections = List(4) { checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)).connectionIndex }
        assertEquals(listOf(0, 1, 2, 3), connections, "no pooled connection is used again")
    }

    @Test
    fun `cancelling the caller cancels the call`() =
        runBlocking {
            withTimeout(30.seconds) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .headersDelay(20, TimeUnit.SECONDS)
                        .body("{}")
                        .build(),
                )
                val started = TimeSource.Monotonic.markNow()
                val call = async(Dispatchers.Default) { http.post(url, listOf("a" to "b")) }
                checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                call.cancel()
                withTimeout(10.seconds) { call.join() }
                assertTrue(call.isCancelled)
                assertTrue(started.elapsedNow() < 10.seconds)
            }
        }

    @Test
    fun `a GET gives the body of a 200 only`() {
        val get = { runBlocking { withTimeout(30.seconds) { http.get(url) } } }
        server.enqueue(MockResponse.Builder().body("""{"keys":[]}""").build())
        assertEquals("""{"keys":[]}""", get()?.toString(Charsets.UTF_8))
        val sent = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("GET", sent.method)
        assertEquals("application/json", sent.headers["Accept"])
        server.enqueue(
            MockResponse
                .Builder()
                .code(404)
                .body("{}")
                .build(),
        )
        assertNull(get())
        server.enqueue(
            MockResponse
                .Builder()
                .code(302)
                .addHeader("Location", "/other")
                .build(),
        )
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertNull(get(), "not followed")
        assertEquals(3, server.requestCount)
        assertEquals("{}", get()?.toString(Charsets.UTF_8), "the redirect's target, asked for itself")
        server.enqueue(MockResponse.Builder().body(Buffer().write(ByteArray(MAX_AUTH_BODY + 1))).build())
        assertNull(get())
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        assertNull(get())
        assertEquals(6, server.requestCount)
    }
}
