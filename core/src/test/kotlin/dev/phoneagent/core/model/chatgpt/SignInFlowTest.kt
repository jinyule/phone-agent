@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.security.SecureRandom
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.time.Duration.Companion.seconds

/**
 * [SignInFlow] with fake sockets, browser, token endpoint and ID token check, in coroutine time:
 * what each attempt sends, what it saves, and what it revokes.
 */
class SignInFlowTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val endpoints = ChatGptEndpoints("https://auth.example.test")
    private val vault = FakeVault()
    private val tokens = FakeTokens()
    private val hostIds = MemoryHostIds(HOST_ID)
    private val listeners = mutableListOf<FakeCallbackListener>()
    private var listenFailure: IOException? = null
    private val opened = mutableListOf<String>()
    private var opens = true
    private var answer: ((state: String) -> String)? = { state -> "code=test-code&state=$state&client_id=$ISSUED" }
    private val checks = mutableListOf<List<Any>>()
    private var idCheck: suspend () -> IdTokenCheck = { IdTokenCheck.Valid(claims()) }
    private val page = CallbackPage("Sign-in", "Go back to PhoneAgent")

    private fun claims(subject: String = "user-test-1") =
        IdClaims(subject, null, AUTH_TIME, "someone@example.test", emailVerified = true)

    private val browser =
        BrowserOpener { url ->
            opened += url
            answer?.let { listeners.last().connect().send(request(it(param(url, "state")))) }
            opens
        }

    private fun request(query: String) = "GET /auth/callback?$query HTTP/1.1\r\nHost: 127.0.0.1:47011\r\n\r\n"

    private fun param(
        url: String,
        name: String,
    ) = checkNotNull(url.toHttpUrl().queryParameter(name)) { "no $name" }

    private fun TestScope.sessions(scope: CoroutineScope = backgroundScope) =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens = { _, _, _, _ -> error("this refresh has no ID token") },
            revocation = { REVOKE_URL },
            clock = { NOW_MS },
            time = testScheduler.timeSource,
            scope = scope,
        )

    private fun TestScope.flow(
        scope: CoroutineScope = backgroundScope,
        sessions: ChatGptSessions = sessions(scope),
    ): SignInFlow =
        SignInFlow(
            endpoints = endpoints,
            sessions = sessions,
            tokens = tokens,
            idTokens = { token, access, context, nowS ->
                checks += listOf(token, access, context, nowS)
                idCheck()
            },
            revoker = Revoker(tokens, { REVOKE_URL }, testScheduler.timeSource, SessionLimits()),
            hostIds = HostIds(hostIds, SecureRandom()),
            random = SecureRandom(),
            clock = { NOW_MS },
            time = testScheduler.timeSource,
            listen = {
                listenFailure?.let { throw it }
                FakeCallbackListener().also { listeners += it }
            },
            scope = scope,
        )

    private fun grant(
        n: Int = 1,
        idToken: String? = "test-id-$n",
        scopes: Set<String>? = null,
    ) = TokenReply.Granted(Grant("test-access-$n", "test-refresh-$n", idToken, 3600, scopes))

    private suspend fun SignInFlow.signIn(mode: SignInMode = SignInMode.New) = attempt(ref, mode, browser, page)

    @Test
    fun `a new registration - listener, browser, exchange with the attempt's secrets, ID token check, saved`() =
        runTest {
            tokens.exchangeReplies += { grant() }
            val attempted = flow().signIn()
            assertEquals(SignInResult.SIGNED_IN, attempted.result)
            assertNull(attempted.unfinished)

            val url = opened.single()
            assertTrue(url.startsWith("https://auth.example.test/api/accounts/authorize?"), url)
            val redirect = "http://127.0.0.1:47011/auth/callback"
            assertEquals(
                listOf(ChatGptEndpoints.DYNAMIC_CLIENT, redirect, HOST_ID),
                listOf(param(url, "client_id"), param(url, "redirect_uri"), param(url, "ext_agent_host_id")),
            )
            val sent = tokens.exchanges.single()
            assertEquals(listOf("test-code", ISSUED, redirect), sent.take(3), "code, client id and redirect URI")
            assertEquals(param(url, "code_challenge"), s256(sent[3]), "the verifier of the challenge sent")

            val check = checks.single()
            assertEquals(listOf<Any>("test-id-1", "test-access-1", NOW_MS / 1000), listOf(check[0], check[1], check[3]))
            val exchange = assertInstanceOf(IdTokenContext.Exchange::class.java, check[2])
            assertEquals(listOf(ISSUED, param(url, "nonce")), listOf(exchange.clientId.value, exchange.nonce))

            val record = assertInstanceOf(SessionRecord.SignedIn::class.java, vault.record(ref))
            val r = record.registration
            assertEquals(
                listOf<Any?>(
                    endpoints.issuer,
                    ISSUED,
                    "user-test-1",
                    "someone@example.test",
                    true,
                    param(url, "nonce"),
                    AUTH_TIME,
                    NOW_MS,
                ),
                listOf<Any?>(
                    r.issuer,
                    r.clientId.value,
                    r.subject,
                    r.email,
                    r.emailVerified,
                    r.nonce,
                    r.authTime,
                    r.createdAtMs,
                ),
            )
            val t = record.tokens
            assertEquals(
                listOf<Any?>(
                    "test-access-1",
                    "test-refresh-1",
                    "test-id-1",
                    NOW_MS + 3_600_000,
                    NOW_MS,
                    ChatGptEndpoints.SCOPES.split(' ').toSet(),
                ),
                listOf<Any?>(t.accessToken, t.refreshToken, t.idToken, t.expiresAtMs, t.issuedAtMs, t.scopes),
            )
            assertTrue(listeners.single().closed)
            assertEquals(emptyList<String>(), tokens.revoked)
        }

    @Test
    fun `each attempt draws its own state, nonce and verifier`() =
        runTest {
            tokens.exchangeReplies += { TokenReply.NotSent }
            tokens.exchangeReplies += { TokenReply.NotSent }
            val flow = flow()
            flow.signIn()
            flow.signIn()
            val (first, second) = opened
            for (name in listOf("state", "nonce", "code_challenge")) {
                assertTrue(param(first, name) != param(second, name), name)
            }
            assertTrue(tokens.exchanges[0][3] != tokens.exchanges[1][3])
        }

    @Test
    fun `without a host id nothing listens and no browser opens`() =
        runTest {
            hostIds.failure = IOException("test: locked")
            assertEquals(SignInResult.HOST_ID_UNAVAILABLE, flow().signIn().result)
            assertEquals(listOf(0, 0), listOf(listeners.size, opened.size))
        }

    @Test
    fun `without a port to listen on no browser opens`() =
        runTest {
            listenFailure = IOException("test: no port")
            assertEquals(SignInResult.NO_LOOPBACK, flow().signIn().result)
            assertEquals(0, opened.size)
        }

    @Test
    fun `no browser - the listener closes and nothing is exchanged`() =
        runTest {
            opens = false
            answer = null
            assertEquals(SignInResult.NO_BROWSER, flow().signIn().result)
            assertTrue(listeners.single().closed)
            assertEquals(0, tokens.exchanges.size)
        }

    @Test
    fun `no callback within ten minutes times out`() =
        runTest {
            answer = null
            assertEquals(SignInResult.TIMED_OUT, flow().signIn().result)
            assertEquals(600_000L, testScheduler.currentTime)
            assertTrue(listeners.single().closed)
        }

    @Test
    fun `a refusal in the callback is denied, and nothing is exchanged or kept`() =
        runTest {
            answer = { state -> "error=access_denied&state=$state" }
            val attempted = flow().signIn()
            assertEquals(SignInResult.DENIED, attempted.result)
            assertNull(attempted.unfinished)
            assertEquals(0, tokens.exchanges.size)
        }

    @Test
    fun `an exchange without tokens saves and revokes nothing, and keeps the issued client for a retry`() =
        runTest {
            val replies =
                listOf(
                    TokenReply.NotSent to SignInResult.NETWORK,
                    TokenReply.Unknown to SignInResult.FAILED,
                    TokenReply.Refused("invalid_grant", 400, null) to SignInResult.CODE_REJECTED,
                    TokenReply.Refused("invalid_request", 400, null) to SignInResult.FAILED,
                )
            val flow = flow()
            val seen =
                replies.map { (reply, _) ->
                    tokens.exchangeReplies += { reply }
                    flow.signIn().let { it.result to it.unfinished?.value }
                }
            assertEquals(replies.map { it.second to ISSUED }, seen)
            assertEquals(listOf(0, 0, 0), listOf(vault.written.size, tokens.revoked.size, checks.size))
        }

    @Test
    fun `tokens without a valid ID token are revoked, not saved`() =
        runTest {
            val flow = flow()
            tokens.exchangeReplies += { grant(1, idToken = null) }
            tokens.exchangeReplies += { grant(2) }
            tokens.exchangeReplies += { grant(3) }
            tokens.revokeReplies.addAll(List(3) { { Revoked.CONFIRMED } })
            val missing = flow.signIn()
            idCheck = { IdTokenCheck.Invalid(IdTokenProblem.NONCE) }
            val invalid = flow.signIn()
            idCheck = { awaitCancellation() }
            val started = testScheduler.currentTime
            val slow = flow.signIn()
            assertEquals(30_000L, testScheduler.currentTime - started, "cut at the check's limit")
            assertEquals(
                List(3) { SignInResult.FAILED to ISSUED },
                listOf(missing, invalid, slow).map {
                    it.result to
                        it.unfinished?.value
                },
            )
            assertEquals(listOf("test-refresh-1", "test-refresh-2", "test-refresh-3"), tokens.revoked)
            assertEquals(List(3) { ISSUED }, tokens.clientIds.map { it.value })
            assertEquals(0, vault.written.size)
        }

    @Test
    fun `a grant without plan use is saved and signs in without it`() =
        runTest {
            tokens.exchangeReplies += { grant(scopes = setOf("openid", "offline_access")) }
            assertEquals(SignInResult.PLAN_DISABLED, flow().signIn().result)
            assertEquals(setOf("openid", "offline_access"), (vault.record(ref) as SessionRecord.SignedIn).tokens.scopes)
        }

    @Test
    fun `a sign-in that cannot be committed is revoked and keeps the record as it was`() =
        runTest {
            val flow = flow()
            vault.put(ref, signedIn(1))
            tokens.exchangeReplies += { grant(2) }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val taken = flow.signIn()
            assertEquals(SignInResult.NOT_NOW to ISSUED, taken.result to taken.unfinished?.value)

            idCheck = { IdTokenCheck.Valid(claims(subject = "user-test-2")) }
            answer = { state -> "code=test-code&state=$state" }
            tokens.exchangeReplies += { grant(3) }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val other = flow.signIn(SignInMode.Again(consent = false))
            assertEquals(SignInResult.OTHER_ACCOUNT, other.result)
            assertNull(other.unfinished, "signing in again leaves no client behind")

            idCheck = { IdTokenCheck.Valid(claims()) }
            vault.failWrites = 3
            tokens.exchangeReplies += { grant(4) }
            tokens.revokeReplies += { Revoked.FAILED }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            assertEquals(SignInResult.SAVE_FAILED, flow.signIn(SignInMode.Again(consent = false)).result)

            assertEquals(listOf("test-refresh-2", "test-refresh-3", "test-refresh-4", "test-refresh-4"), tokens.revoked)
            assertEquals("test-access-1", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
        }

    @Test
    fun `signing in again uses the saved client with hints, and keeps the creation time`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.exchangeReplies += { grant(2) }
            answer = { state -> "code=test-code&state=$state" }
            val attempted = flow().signIn(SignInMode.Again(consent = true))
            assertEquals(SignInResult.SIGNED_IN, attempted.result)
            val url = opened.single()
            assertEquals(
                listOf(TEST_CLIENT.value, "test-id-1", "someone@example.test", "consent"),
                listOf("client_id", "id_token_hint", "login_hint", "prompt").map { param(url, it) },
            )
            assertEquals(TEST_CLIENT.value, tokens.exchanges.single()[1])
            val record = vault.record(ref) as SessionRecord.SignedIn
            assertEquals(
                listOf<Any>("test-access-2", TEST_REGISTRATION.createdAtMs),
                listOf(record.tokens.accessToken, record.registration.createdAtMs),
            )
        }

    @Test
    fun `hints only from a signed-in ID token and a verified email, and nothing to sign in again to is not now`() =
        runTest {
            val unverified =
                Registration(
                    endpoints.issuer,
                    TEST_CLIENT,
                    "user-test-1",
                    "someone@example.test",
                    false,
                    "n",
                    null,
                    NOW_MS,
                )
            answer = null
            val flow = flow()
            val setAside = SecretRef("chatgpt-test-3")
            vault.put(ref, SessionRecord.NeedsSignIn(unverified, SignInReason.EXPIRED))
            vault.put(setAside, SessionRecord.Refreshing(unverified, testTokens(1)))
            for (each in listOf(ref, setAside)) {
                assertEquals(SignInResult.TIMED_OUT, flow.attempt(each, SignInMode.Again(false), browser, page).result)
            }
            assertEquals(
                List(2) { listOf<String?>(TEST_CLIENT.value, null, null, null) },
                opened.map { link ->
                    val url = link.toHttpUrl()
                    listOf("client_id", "id_token_hint", "login_hint", "prompt").map(url::queryParameter)
                },
            )

            val signingOut = SecretRef("chatgpt-test-4")
            vault.put(signingOut, SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-1"))
            val missing = SecretRef("chatgpt-test-2")
            val notNow = listOf(signingOut, missing).map { flow.attempt(it, SignInMode.Again(false), browser, page) }
            assertEquals(List(2) { SignInResult.NOT_NOW }, notNow.map { it.result })
            assertEquals(2, listeners.size, "nothing listened")
        }

    @Test
    fun `a retry reuses the issued client without hints and commits as a new registration`() =
        runTest {
            tokens.exchangeReplies += { grant() }
            val issued = checkNotNull(ClientId.parse(ISSUED))
            val attempted = flow().signIn(SignInMode.Retry(issued))
            assertEquals(SignInResult.SIGNED_IN, attempted.result)
            val url = opened.single().toHttpUrl()
            assertEquals(
                listOf<String?>(ISSUED, null, null, null),
                listOf("client_id", "id_token_hint", "login_hint", "prompt").map(url::queryParameter),
            )
            assertEquals(
                ISSUED,
                vault
                    .record(ref)
                    ?.registration
                    ?.clientId
                    ?.value,
            )
        }

    @Test
    fun `an exchange that throws fails its caller only, and the next attempt signs in`() =
        runTest {
            tokens.exchangeReplies += { throw BrokenEndpoint() }
            tokens.exchangeReplies += { grant() }
            val shared = Job()
            val flow = flow(CoroutineScope(backgroundScope.coroutineContext + shared))
            assertInstanceOf(BrokenEndpoint::class.java, broken { flow.signIn() })
            assertTrue(shared.isActive, "the scope the sign-in was given goes on")
            assertTrue(listeners.single().closed)
            assertEquals(SignInResult.SIGNED_IN, flow.signIn().result)
            shared.cancel()
        }

    @Test
    fun `a caller that stops waiting lets the exchange finish, then revokes instead of saving`() =
        runTest {
            val gate = CompletableDeferred<TokenReply>()
            tokens.exchangeReplies += { gate.await() }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val flow = flow()
            val attempt = async { flow.signIn() }
            runCurrent()
            assertEquals(1, tokens.exchanges.size)
            attempt.cancel()
            runCurrent()
            assertTrue(attempt.isCancelled)
            gate.complete(grant())
            runCurrent()
            assertEquals(listOf("test-refresh-1"), tokens.revoked)
            assertEquals(0, vault.written.size)
        }

    @Test
    fun `cancellation before the first write discards a sign-in queued behind a renewal`() =
        runTest(timeout = 10.seconds) {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            tokens.exchangeReplies += { grant(3) }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            answer = { state -> "code=test-code&state=$state" }
            val sessions = sessions()
            val flow = flow(sessions = sessions)
            val renewing = async { sessions.secret(ref, SecretValue("test-access-1")).value }
            val attempt = async { flow.signIn(SignInMode.Again(consent = false)) }
            try {
                runCurrent()
                assertEquals(1, tokens.refreshed.size)
                assertEquals(1, checks.size)
                assertEquals(1, vault.written.size, "only the refresh marker has reached storage")
                withTimeout(5.seconds) { attempt.cancelAndJoin() }
                gate.complete(granted(2))
                runCurrent()
                assertEquals("test-access-2", withTimeout(5.seconds) { renewing.await() })
                val record = assertInstanceOf(SessionRecord.SignedIn::class.java, vault.record(ref))
                assertEquals("test-access-2", record.tokens.accessToken)
                assertEquals(listOf("test-refresh-3"), tokens.revoked)
            } finally {
                gate.complete(granted(2))
                withTimeout(5.seconds) { attempt.cancelAndJoin() }
                withTimeout(5.seconds) { renewing.cancelAndJoin() }
            }
        }

    @Test
    fun `a cancel takes effect at once, before the cancelled caller runs again`() =
        runTest(timeout = 10.seconds) {
            // The caller's dispatcher runs only when the test says so: not between the cancel and the commit.
            val callerScheduler = TestCoroutineScheduler()
            val callerJob = SupervisorJob()
            val callerScope = CoroutineScope(callerJob + StandardTestDispatcher(callerScheduler))
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            tokens.exchangeReplies += { grant(3) }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            answer = { state -> "code=test-code&state=$state" }
            val sessions = sessions()
            val flow = flow(sessions = sessions)
            val renewing = async { sessions.secret(ref, SecretValue("test-access-1")).value }
            val attempt = callerScope.async { flow.signIn(SignInMode.Again(consent = false)) }
            try {
                callerScheduler.runCurrent()
                runCurrent()
                assertEquals(1, checks.size)
                assertEquals(1, vault.written.size, "only the refresh marker has reached storage")
                attempt.cancel()
                gate.complete(granted(2))
                runCurrent()
                assertEquals("test-access-2", withTimeout(5.seconds) { renewing.await() })
                assertEquals("test-access-2", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
                assertEquals(listOf("test-refresh-3"), tokens.revoked)
            } finally {
                gate.complete(granted(2))
                callerJob.cancel()
                callerScheduler.runCurrent()
                withTimeout(5.seconds) { callerJob.join() }
                withTimeout(5.seconds) { renewing.cancelAndJoin() }
            }
        }

    @Test
    fun `on one dispatcher a cancel after the renewal's reply still stops the queued commit`() =
        runTest(timeout = 10.seconds) {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            tokens.exchangeReplies += { grant(3) }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            answer = { state -> "code=test-code&state=$state" }
            val sessions = sessions()
            val flow = flow(sessions = sessions)
            val renewing = async { sessions.secret(ref, SecretValue("test-access-1")).value }
            val attempt = async { flow.signIn(SignInMode.Again(consent = false)) }
            try {
                runCurrent()
                assertEquals(1, vault.written.size, "only the refresh marker has reached storage")
                gate.complete(granted(2))
                attempt.cancel()
                runCurrent()
                assertEquals("test-access-2", withTimeout(5.seconds) { renewing.await() })
                withTimeout(5.seconds) { attempt.join() }
                assertEquals("test-access-2", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
                assertEquals(listOf("test-refresh-3"), tokens.revoked)
            } finally {
                gate.complete(granted(2))
                withTimeout(5.seconds) { attempt.cancelAndJoin() }
                withTimeout(5.seconds) { renewing.cancelAndJoin() }
            }
        }

    @Test
    fun `a commit whose write began stands once its caller stops waiting, and nothing is revoked`() =
        runTest {
            val writing = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val slow =
                object : ChatGptVault by vault {
                    override suspend fun write(
                        ref: SecretRef,
                        record: ByteArray,
                    ) {
                        writing.complete(Unit)
                        gate.await()
                        vault.write(ref, record)
                    }
                }
            tokens.exchangeReplies += { grant() }
            val sessions =
                ChatGptSessions(
                    vault = slow,
                    tokens = tokens,
                    idTokens = { _, _, _, _ -> error("a sign-in does not refresh") },
                    revocation = { REVOKE_URL },
                    clock = { NOW_MS },
                    time = testScheduler.timeSource,
                    scope = backgroundScope,
                )
            val flow = flow(sessions = sessions)
            val attempt = async { flow.signIn() }
            runCurrent()
            assertTrue(writing.isCompleted, "the commit's write has begun")
            attempt.cancel()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertTrue(attempt.isCancelled)
            assertEquals("test-access-1", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
            assertEquals(emptyList<String>(), tokens.revoked)
            assertEquals("test-access-1", sessions.secret(ref, null).value)
        }

    @Test
    fun `a caller whose context has no job still signs in`() =
        runTest {
            tokens.exchangeReplies += { grant() }
            val flow = flow()
            var outcome: Result<SignInResult>? = null
            // Started by hand: the caller's context has a dispatcher and no Job.
            suspend { flow.signIn().result }
                .startCoroutine(Continuation(StandardTestDispatcher(testScheduler)) { outcome = it })
            runCurrent()
            assertEquals(Result.success(SignInResult.SIGNED_IN), outcome)
            assertEquals("test-access-1", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
            assertEquals(emptyList<String>(), tokens.revoked)
        }

    @Test
    fun `a slow browser open shares the callback deadline`() =
        runTest(timeout = 10.seconds) {
            val slowBrowser =
                BrowserOpener {
                    delay(601.seconds)
                    true
                }
            val attempt = flow().attempt(ref, SignInMode.New, slowBrowser, page)
            assertEquals(SignInResult.TIMED_OUT, attempt.result)
            assertTrue(listeners.single().closed)
            assertEquals(600_000L, testScheduler.currentTime)
        }

    @Test
    fun `a sign-in whose tokens would not fit a record is not saved, and its refresh token is revoked`() =
        runTest {
            val long = "\"".repeat(MAX_TOKEN_LENGTH)
            tokens.exchangeReplies += { TokenReply.Granted(Grant(long, long, "test-id-1", 3600, null)) }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            assertEquals(SignInResult.FAILED, flow().signIn().result)
            assertEquals(0, vault.written.size)
            assertEquals(listOf(long), tokens.revoked)
        }

    @Test
    fun `the ID token check limit must be positive`() {
        assertThrows<IllegalArgumentException> { SignInLimits(verify = 0.seconds) }
        assertEquals(30.seconds, SignInLimits().verify)
    }
}

/** A host id store in memory that fails reads while [failure] is set. */
private class MemoryHostIds(
    private var saved: String?,
) : HostIdStore {
    var failure: IOException? = null

    override suspend fun read(): String? {
        failure?.let { throw it }
        return saved
    }

    override suspend fun write(value: String) {
        saved = value
    }
}

private const val HOST_ID = "urn:uuid:12345678-1234-4234-8234-123456789abc"
private const val ISSUED = "oaiapp_issued"
private const val AUTH_TIME = 1_799_999_400L
