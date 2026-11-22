package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * Sign-in end to end, as [ChatGpt.create] assembles it, against a local issuer: a browser that
 * follows the authorization to the real loopback callback, the code exchange, the ID token
 * verified with the issuer's JWKS, a refresh, sign-out with revocation, and signing in again with
 * the same client.
 */
@Suppress("InjectDispatcher") // Real sockets: blocking calls need the I/O dispatcher production uses.
class ChatGptEndToEndTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val issuer = "http://127.0.0.1:${server.port}"
    private val key = TestKey("test-kid")
    private val ref = SecretRef("chatgpt-test-1")
    private val vault = FakeVault()
    private val grants = AtomicInteger()
    private val callbacks = ConcurrentLinkedQueue<Int>()
    private val requests = ConcurrentLinkedQueue<String>()

    @Volatile
    private var nonce: String? = null

    @AfterEach
    fun closeServer() = server.close()

    private val hostIds =
        object : HostIdStore {
            @Volatile
            var saved: String? = null

            override suspend fun read(): String? = saved

            override suspend fun write(value: String) {
                saved = value
            }
        }

    /** Follows the authorization at once: the callback a server would redirect to, on its own thread. */
    private val browser =
        BrowserOpener { url ->
            val authorize = url.toHttpUrl()
            nonce = authorize.queryParameter("nonce")
            val issued =
                if (authorize.queryParameter("client_id") ==
                    ChatGptEndpoints.DYNAMIC_CLIENT
                ) {
                    "&client_id=$CLIENT"
                } else {
                    ""
                }
            val callback = "${authorize.queryParameter(
                "redirect_uri",
            )}?code=test-code&state=${authorize.queryParameter("state")}$issued"
            thread {
                val connection = URI(callback).toURL().openConnection() as HttpURLConnection
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                callbacks += connection.responseCode
                connection.disconnect()
            }
            true
        }

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val form = request.body?.utf8().orEmpty()
                    requests += "${request.method} ${request.url.encodedPath} $form"
                    return when (request.url.encodedPath) {
                        "/.well-known/jwks.json" -> {
                            json(jwks(key.jwk()))
                        }

                        "/.well-known/openid-configuration" -> {
                            json("""{"issuer":"$issuer","revocation_endpoint":"$issuer/oauth/revoke"}""")
                        }

                        "/api/accounts/oauth/token" -> {
                            json(
                                grant(
                                    grants.incrementAndGet(),
                                    exchange =
                                        "grant_type=authorization_code" in form,
                                ),
                            )
                        }

                        "/oauth/revoke" -> {
                            MockResponse.Builder().code(200).build()
                        }

                        else -> {
                            MockResponse.Builder().code(404).build()
                        }
                    }
                }
            }
    }

    private fun json(body: String) =
        MockResponse
            .Builder()
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    private fun grant(
        n: Int,
        exchange: Boolean,
    ): String {
        val access = "test-access-$n"
        val nowS = NOW_MS / 1000
        val nonceClaim = if (exchange) ""","nonce":"$nonce"""" else ""
        val payload =
            """{"iss":"$issuer","aud":"$CLIENT","sub":"user-test-1","iat":$nowS,"exp":${nowS + 3600}""" +
                ""","email":"someone@example.test","email_verified":true,"at_hash":"${atHashOf(access)}"$nonceClaim}"""
        val idToken = key.sign("""{"alg":"RS256","kid":"test-kid","typ":"JWT"}""", payload)
        return """{"access_token":"$access","refresh_token":"test-refresh-$n","id_token":"$idToken",""" +
            """"token_type":"Bearer","expires_in":3600,"scope":"${ChatGptEndpoints.SCOPES}"}"""
    }

    @Test
    fun `sign in, renew, sign out with revocation, sign in again with the same client`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            runBlocking {
                withTimeout(60.seconds) {
                    val chatGpt =
                        assembled(ChatGptEndpoints(issuer), vault, hostIds, Dispatchers.IO, scope, clock = { NOW_MS })
                    val page = CallbackPage("Sign-in", "Go back to PhoneAgent")
                    val first = chatGpt.newRegistration(ref).signIn(browser, page)
                    assertEquals(SignInResult.SIGNED_IN, first.result)
                    val sessions = chatGpt.sessions
                    assertEquals("test-access-1", sessions.secret(ref, null).value)
                    assertEquals("test-access-2", sessions.secret(ref, SecretValue("test-access-1")).value)
                    assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
                    assertEquals(SessionState.SIGNED_OUT, sessions.status(ref).state)
                    assertEquals(SignInResult.SIGNED_IN, chatGpt.signInAgain(ref).signIn(browser, page).result)
                    assertEquals("test-access-3", sessions.secret(ref, null).value)
                }
            }
        } finally {
            scope.cancel()
        }
        val sent = requests.toList()
        val paths = sent.map { it.substringBeforeLast(' ') }
        assertEquals(
            listOf(
                "POST /api/accounts/oauth/token",
                "GET /.well-known/jwks.json",
                "POST /api/accounts/oauth/token",
                "GET /.well-known/openid-configuration",
                "POST /oauth/revoke",
                "POST /api/accounts/oauth/token",
            ),
            paths,
        )
        assertTrue("grant_type=authorization_code&client_id=$CLIENT&code=test-code&code_verifier=" in sent[0], sent[0])
        assertTrue("grant_type=refresh_token&client_id=$CLIENT&refresh_token=test-refresh-1&" in sent[2], sent[2])
        assertTrue(sent[4].endsWith("token=test-refresh-2&token_type_hint=refresh_token&client_id=$CLIENT"), sent[4])
        assertTrue("client_id=$CLIENT&code=test-code" in sent[5], "the saved client: ${sent[5]}")
        assertEquals(listOf(200, 200), callbacks.toList())
        val record = vault.record(ref) as SessionRecord.SignedIn
        assertEquals(
            listOf<Any?>(CLIENT, "test-refresh-3", true),
            listOf(record.registration.clientId.value, record.tokens.refreshToken, record.tokens.plan),
        )
        assertEquals(checkNotNull(hostIds.saved), HostId.parse(checkNotNull(hostIds.saved))?.value)
    }

    @Test
    fun `the production assembly makes no request until asked`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val chatGpt = ChatGpt.create(vault, hostIds, Dispatchers.IO, scope)
            runBlocking {
                withTimeout(
                    10.seconds,
                ) { assertEquals(SessionState.MISSING, chatGpt.sessions.status(ref).state) }
            }
            assertTrue(chatGpt.newRegistration(ref) !== chatGpt.newRegistration(ref), "a page per sign-in screen")
        } finally {
            scope.cancel()
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `the production clock is the system's`() {
        val before = System.currentTimeMillis()
        val read = SYSTEM_CLOCK.nowMs()
        assertTrue(read in before..System.currentTimeMillis(), "$read")
    }
}

private const val CLIENT = "oaiapp_test-client"
private const val TIMEOUT_MS = 10_000
