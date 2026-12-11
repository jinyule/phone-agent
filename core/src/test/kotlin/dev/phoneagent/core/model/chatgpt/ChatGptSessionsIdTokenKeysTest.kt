@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.net.InetAddress
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * A refresh whose ID token could not be checked (no keys to be had, or out of time) keeps the new
 * tokens without that ID token; one whose ID token fails its check ends the sign-in. The keys come
 * from a [JwksCache] on a local server, its time from [keysTime].
 */
@Suppress("InjectDispatcher") // Real sockets: blocking OkHttp calls need the I/O dispatcher production uses.
class ChatGptSessionsIdTokenKeysTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val ref = SecretRef("chatgpt-test-1")
    private val vault = FakeVault().also { it.put(ref, signedIn(1)) }
    private val tokens = FakeTokens()
    private val key = TestKey("key-1")
    private val keysTime = TestTimeSource()
    private val keys = JwksCache(AuthHttp(Dispatchers.IO), "http://127.0.0.1:${server.port}/jwks".toHttpUrl(), keysTime)

    @AfterEach
    fun stop() {
        server.close()
    }

    @Test
    fun `new tokens are kept without the ID token when its keys cannot be had, and the next refresh checks again`() {
        server.enqueue(MockResponse.Builder().code(500).build())
        tokens.refreshReplies += { granted(2, idToken = idToken(2)) }
        tokens.refreshReplies += { granted(3, idToken = idToken(3)) }
        withSessions { sessions ->
            assertEquals("test-access-2", sessions.token(rejected = "test-access-1"))
            val kept = signedInRecord()
            assertEquals(
                listOf("test-access-2", "test-refresh-2", "test-id-1"),
                listOf(kept.tokens.accessToken, kept.tokens.refreshToken, kept.tokens.idToken),
                "new tokens with the ID token last checked",
            )
            assertEquals(identity(TEST_REGISTRATION), identity(kept.registration))
            keysTime += 1.minutes
            server.enqueue(MockResponse.Builder().body(jwks(key.jwk())).build())
            assertEquals("test-access-3", sessions.token(rejected = "test-access-2"))
        }
        assertEquals(idToken(3), signedInRecord().tokens.idToken, "checked on the next refresh")
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a kid not among keys fetched under a minute ago counts as keys not to be had`() {
        server.enqueue(MockResponse.Builder().body(jwks(key.jwk())).build())
        tokens.refreshReplies += { granted(2, idToken = idToken(2)) }
        tokens.refreshReplies += { granted(3, idToken = idToken(3, TestKey("key-2"))) }
        withSessions { sessions ->
            assertEquals("test-access-2", sessions.token(rejected = "test-access-1"))
            assertEquals("test-access-3", sessions.token(rejected = "test-access-2"), "within a minute of the fetch")
        }
        assertEquals(idToken(2), signedInRecord().tokens.idToken, "the ID token last checked")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `keys fetched for the refresh without the token's kid end the sign-in as uncertain`() {
        server.enqueue(MockResponse.Builder().body(jwks(TestKey("key-2").jwk())).build())
        tokens.refreshReplies += { granted(2, idToken = idToken(2)) }
        withSessions { sessions ->
            assertEquals("SignInExpired", sessions.token(rejected = "test-access-1").substringBefore(':'))
        }
        assertEquals(SignInReason.UNCERTAIN, (vault.record(ref) as? SessionRecord.NeedsSignIn)?.reason)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a signature its kid's key does not verify ends the sign-in as uncertain`() {
        server.enqueue(MockResponse.Builder().body(jwks(key.jwk())).build())
        tokens.refreshReplies += { granted(2, idToken = idToken(2, TestKey("key-1"))) }
        withSessions { sessions ->
            assertEquals("SignInExpired", sessions.token(rejected = "test-access-1").substringBefore(':'))
        }
        assertEquals(SignInReason.UNCERTAIN, (vault.record(ref) as? SessionRecord.NeedsSignIn)?.reason)
    }

    @Test
    fun `an ID token check that runs out of time keeps the new tokens without it`() =
        runTest {
            tokens.refreshReplies += { granted(2, idToken = "test-id-2") }
            val sessions =
                ChatGptSessions(
                    vault = vault,
                    tokens = tokens,
                    idTokens = { _, _, _, _ -> awaitCancellation() },
                    revocation = { REVOKE_URL },
                    clock = { NOW_MS },
                    time = testScheduler.timeSource,
                    scope = backgroundScope,
                )
            assertEquals("test-access-2", sessions.token(rejected = "test-access-1"))
            assertEquals(30_000L, testScheduler.currentTime, "cut at the verification limit")
            val kept = signedInRecord().tokens
            assertEquals(listOf("test-refresh-2", "test-id-1"), listOf(kept.refreshToken, kept.idToken))
        }

    /** Runs [block] on sessions that check ID tokens with [keys], on the real clock, within 30 s. */
    private fun withSessions(block: suspend (ChatGptSessions) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sessions =
                    ChatGptSessions(
                        vault = vault,
                        tokens = tokens,
                        idTokens = IdTokenVerifier(TEST_REGISTRATION.issuer, keys = keys),
                        revocation = { REVOKE_URL },
                        clock = { NOW_MS },
                        time = TimeSource.Monotonic,
                        scope = scope,
                    )
                withTimeout(30.seconds) { block(sessions) }
            } finally {
                withTimeout(5.seconds) { scope.coroutineContext.job.cancelAndJoin() }
            }
        }

    /** The token handed out for [ref] once [rejected] was refused, or the class and message of what was thrown. */
    private suspend fun ChatGptSessions.token(rejected: String): String =
        try {
            secret(ref, SecretValue(rejected)).value
        } catch (expected: ModelError) {
            "${expected::class.simpleName}: ${expected.message}"
        }

    private fun signedInRecord(): SessionRecord.SignedIn =
        assertInstanceOf(SessionRecord.SignedIn::class.java, vault.record(ref))

    /** An ID token for the registration's account, numbered [n] in its `sid`, signed by [signer] under its `kid`. */
    private fun idToken(
        n: Int,
        signer: TestKey = key,
    ): String {
        val nowS = NOW_MS / 1000
        val claims =
            """{"iss":"${TEST_REGISTRATION.issuer}","aud":"${TEST_CLIENT.value}","sub":"user-test-1",""" +
                """"sid":"sid-test-$n","exp":${nowS + 3600},"iat":$nowS}"""
        return signer.sign("""{"alg":"RS256","kid":"${signer.kid}"}""", claims)
    }
}

/** What a refresh must leave as it was: everything of [registration] but its notice flag. */
private fun identity(registration: Registration): List<Any?> =
    with(registration) { listOf(issuer, clientId, subject, email, emailVerified, nonce, authTime, createdAtMs) }
