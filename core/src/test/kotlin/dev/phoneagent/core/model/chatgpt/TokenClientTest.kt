package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** [TokenClient]: the forms it sends, the checks on a token response, and how each answer is classified. */
@Suppress("InjectDispatcher") // Real sockets: blocking OkHttp calls need the I/O dispatcher production uses.
class TokenClientTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val endpoints = ChatGptEndpoints("http://127.0.0.1:${server.port}")
    private val client = TokenClient(endpoints, AuthHttp(Dispatchers.IO))
    private val clientId = checkNotNull(ClientId.parse("oaiapp_test-client"))

    @AfterEach
    fun closeServer() = server.close()

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(30.seconds) { block() } }

    private fun refresh(): TokenReply = run { client.refresh(clientId, OLD_REFRESH) }

    private fun answer(
        status: Int,
        body: String,
        vararg headers: Pair<String, String>,
    ) {
        val response = MockResponse.Builder().code(status).body(body)
        headers.forEach { (name, value) -> response.addHeader(name, value) }
        server.enqueue(response.build())
    }

    private fun form(): Map<String, String> =
        checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)?.body?.utf8())
            .split('&')
            .associate { pair ->
                pair.substringBefore('=') to
                    java.net.URLDecoder.decode(pair.substringAfter('='), Charsets.UTF_8)
            }

    private fun body(vararg members: Pair<String, String?>): String {
        val all = GOOD.toMutableMap()
        members.forEach { (name, json) -> if (json == null) all.remove(name) else all[name] = json }
        return all.entries.joinToString(",", "{", "}") { (name, json) -> "\"$name\":$json" }
    }

    private fun parsed(body: String): Grant? = grant(checkNotNull(strictObject(body.toByteArray())), OLD_REFRESH)

    @Test
    fun `a code exchange sends the attempt's values and no secret`() {
        answer(200, body())
        val granted =
            assertInstanceOf(
                TokenReply.Granted::class.java,
                run {
                    client.exchange("the-code", clientId, REDIRECT, "the-verifier")
                },
            )
        assertEquals("test-access-2", granted.grant.accessToken)
        assertEquals(
            mapOf(
                "grant_type" to "authorization_code",
                "client_id" to "oaiapp_test-client",
                "code" to "the-code",
                "code_verifier" to "the-verifier",
                "redirect_uri" to REDIRECT,
                "resource" to "https://api.openai.com/v1",
            ),
            form(),
        )
    }

    @Test
    fun `a refresh sends the refresh token without a scope, to the token endpoint`() {
        answer(200, body())
        val grant = assertInstanceOf(TokenReply.Granted::class.java, refresh()).grant
        val sent = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/api/accounts/oauth/token", sent.url.encodedPath)
        val form =
            checkNotNull(sent.body?.utf8()).split('&').associate {
                it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
        assertEquals(
            mapOf(
                "grant_type" to "refresh_token",
                "client_id" to "oaiapp_test-client",
                "refresh_token" to OLD_REFRESH,
                "resource" to "https://api.openai.com/v1",
            ),
            form,
        )
        assertEquals("test-refresh-2", grant.refreshToken)
        assertEquals("test-id-2", grant.idToken)
        assertEquals(3600L, grant.expiresInS)
        assertEquals(setOf("openid", "offline_access", ChatGptEndpoints.PLAN_SCOPE), grant.scopes)
        assertEquals("Grant(***)", grant.toString())
    }

    @Test
    fun `a revocation sends the refresh token with its hint and the client id`() {
        val url = "http://127.0.0.1:${server.port}/oauth/revoke".toHttpUrl()
        answer(200, "")
        assertSame(Revoked.CONFIRMED, run { client.revoke(url, clientId, OLD_REFRESH) })
        assertEquals(
            mapOf(
                "token" to OLD_REFRESH,
                "token_type_hint" to "refresh_token",
                "client_id" to "oaiapp_test-client",
            ),
            form(),
        )
        answer(200, "{}")
        assertSame(Revoked.CONFIRMED, run { client.revoke(url, clientId, OLD_REFRESH) })
        for (status in listOf(400, 401, 404, 302)) {
            answer(status, """{"error":"invalid_request"}""")
            assertSame(Revoked.REFUSED, run { client.revoke(url, clientId, OLD_REFRESH) }, "$status")
        }
        for (status in listOf(500, 503)) {
            answer(status, "")
            assertSame(Revoked.FAILED, run { client.revoke(url, clientId, OLD_REFRESH) }, "$status")
        }
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        assertSame(Revoked.FAILED, run { client.revoke(url, clientId, OLD_REFRESH) }, "unanswered")
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertSame(
            Revoked.FAILED,
            run {
                client.revoke("http://127.0.0.1:$closed/r".toHttpUrl(), clientId, OLD_REFRESH)
            },
            "not sent",
        )
    }

    @Test
    fun `a well-formed response passes, with optional members absent or null`() {
        assertNotNull(parsed(body()))
        assertNotNull(parsed(body("token_type" to "\"bearer\"")))
        assertNotNull(parsed(body("token_type" to "\"BEARER\"")))
        assertNotNull(parsed(body("expires_in" to "60")))
        assertNotNull(parsed(body("expires_in" to "86400")))
        assertNotNull(parsed(body("earliest_refresh_at" to null)))
        assertNotNull(parsed(body("earliest_refresh_at" to "null")))
        val bare = checkNotNull(parsed(body("id_token" to null, "scope" to null)))
        assertNull(bare.idToken)
        assertNull(bare.scopes, "no scope: the grant is unchanged")
        assertNull(checkNotNull(parsed(body("id_token" to "null", "scope" to "null"))).scopes)
        assertEquals(setOf("openid"), checkNotNull(parsed(body("scope" to "\"openid\""))).scopes)
        val longest = "t".repeat(MAX_TOKEN_LENGTH)
        assertEquals(longest, checkNotNull(parsed(body("access_token" to "\"$longest\""))).accessToken)
        assertNotNull(grant(checkNotNull(strictObject(body().toByteArray())), null), "an exchange replaces nothing")
    }

    @Test
    fun `every check on a token response refuses it`() {
        val refused =
            listOf(
                "access_token" to null,
                "access_token" to "\"\"",
                "access_token" to "\"a b\"",
                "access_token" to "\" lead\"",
                "access_token" to "\"tab\\tx\"",
                "access_token" to "\"café\"",
                "access_token" to "\"${"t".repeat(MAX_TOKEN_LENGTH + 1)}\"",
                "access_token" to "1",
                "refresh_token" to null,
                "refresh_token" to "null",
                "refresh_token" to "\"$OLD_REFRESH\"",
                "refresh_token" to "\"a\\nb\"",
                "id_token" to "\"\"",
                "id_token" to "\"a b\"",
                "id_token" to "{}",
                "token_type" to null,
                "token_type" to "\"mac\"",
                "token_type" to "\"Bearer \"",
                "token_type" to "1",
                "expires_in" to null,
                "expires_in" to "59",
                "expires_in" to "86401",
                "expires_in" to "\"3600\"",
                "expires_in" to "3600.0",
                "expires_in" to "3.6e3",
                "expires_in" to "6e1",
                "expires_in" to "true",
                "scope" to "\"\"",
                "scope" to "\"openid  email\"",
                "scope" to "\" openid\"",
                "scope" to "\"openid \"",
                "scope" to "\"a\\\"b\"",
                "scope" to "\"a\\\\b\"",
                "scope" to "[\"openid\"]",
                "earliest_refresh_at" to "\"soon\"",
                "earliest_refresh_at" to "1.5",
                "earliest_refresh_at" to "1e3",
            )
        val passed = refused.filter { (name, json) -> parsed(body(name to json)) != null }
        assertEquals(emptyList<Pair<String, String?>>(), passed)
    }

    @Test
    fun `a 4xx with an OAuth error is a refusal, with its code, status and wait`() {
        answer(400, """{"error":"refresh_token_reused","error_description":"x"}""")
        val reused = assertInstanceOf(TokenReply.Refused::class.java, refresh())
        assertEquals("refresh_token_reused", reused.code)
        assertEquals(400, reused.status)
        assertNull(reused.retryAfterMs)
        answer(429, """{"error":"rate_limit_exceeded"}""", "Retry-After" to "7")
        assertEquals(7_000L, assertInstanceOf(TokenReply.Refused::class.java, refresh()).retryAfterMs)
        for (wait in listOf("Wed, 21 Oct 2026 07:28:00 GMT", "-1", "1.5", "1234567890")) {
            answer(429, """{"error":"rate_limit_exceeded"}""", "Retry-After" to wait)
            assertNull(assertInstanceOf(TokenReply.Refused::class.java, refresh()).retryAfterMs, wait)
        }
        answer(401, """{"error":"invalid_client"}""")
        assertEquals(401, assertInstanceOf(TokenReply.Refused::class.java, refresh()).status)
        answer(499, """{"error":"a.b_c9"}""")
        assertEquals("a.b_c9", assertInstanceOf(TokenReply.Refused::class.java, refresh()).code)
    }

    @Test
    fun `anything else after the request went out is unknown`() {
        val unknown =
            listOf(
                200 to "",
                200 to "not json",
                200 to body("access_token" to null),
                200 to body("refresh_token" to "\"$OLD_REFRESH\""),
                201 to body(),
                302 to "",
                400 to "",
                400 to "<html>blocked</html>",
                400 to """{"error":1}""",
                400 to """{"error":"Bad_Code"}""",
                400 to """{"error":""}""",
                400 to """{"error":"${"a".repeat(65)}"}""",
                400 to """{"error_description":"x"}""",
                403 to """{"error":"x","error":"y"}""",
                500 to """{"error":"server_error"}""",
                502 to "",
                503 to """{"error":"temporarily_unavailable"}""",
            )
        val classified =
            unknown.filter { (status, body) ->
                answer(status, body)
                refresh() !== TokenReply.Unknown
            }
        assertEquals(emptyList<Pair<Int, String>>(), classified)
        server.enqueue(
            MockResponse
                .Builder()
                .code(400)
                .body(
                    Buffer().writeUtf8("""{"error":"x"}""" + " ".repeat(MAX_AUTH_BODY)),
                ).build(),
        )
        assertSame(TokenReply.Unknown, refresh(), "an oversized error body")
        server.enqueue(MockResponse.Builder().body(Buffer().writeUtf8(body() + " ".repeat(MAX_AUTH_BODY))).build())
        assertSame(TokenReply.Unknown, refresh(), "an oversized success body")
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        assertSame(TokenReply.Unknown, refresh(), "no answer")
    }

    @Test
    fun `a request that never went out is not sent`() {
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val offline = TokenClient(ChatGptEndpoints("http://127.0.0.1:$closed"), AuthHttp(Dispatchers.IO))
        assertSame(TokenReply.NotSent, run { offline.refresh(clientId, OLD_REFRESH) })
        assertSame(TokenReply.NotSent, run { offline.exchange("c", clientId, REDIRECT, "v") })
        assertFalse(server.requestCount > 0)
    }

    private companion object {
        const val OLD_REFRESH = "test-refresh-1"
        const val REDIRECT = "http://127.0.0.1:54321/auth/callback"
        val GOOD =
            linkedMapOf(
                "access_token" to "\"test-access-2\"",
                "refresh_token" to "\"test-refresh-2\"",
                "id_token" to "\"test-id-2\"",
                "token_type" to "\"Bearer\"",
                "expires_in" to "3600",
                "scope" to "\"openid offline_access ${ChatGptEndpoints.PLAN_SCOPE}\"",
                "earliest_refresh_at" to "1790000000",
            )
    }
}
