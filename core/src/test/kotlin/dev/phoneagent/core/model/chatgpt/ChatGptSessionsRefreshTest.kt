@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * [ChatGptSessions.secret] and renewal: when a token goes out, when
 * a refresh is sent, and what each answer leaves on disk.
 */
class ChatGptSessionsRefreshTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val vault = FakeVault()
    private val tokens = FakeTokens()
    private var now = NOW_MS
    private val contexts = mutableListOf<IdTokenContext>()
    private var idCheck: suspend () -> IdTokenCheck = {
        IdTokenCheck.Valid(IdClaims("user-test-1", null, null, null, false))
    }

    private fun TestScope.sessions(
        checker: IdTokenChecker? = null,
        scope: CoroutineScope = backgroundScope,
    ): ChatGptSessions =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens =
                checker ?: IdTokenChecker { _, _, context, nowS ->
                    contexts += context
                    assertEquals(now / 1000, nowS)
                    idCheck()
                },
            revocation = { REVOKE_URL },
            clock = { now },
            time = testScheduler.timeSource,
            scope = scope,
        )

    private suspend fun ChatGptSessions.token(rejected: String? = null): String =
        secret(ref, rejected?.let(::SecretValue)).value

    @Test
    fun `a token neither rejected nor due goes out without a refresh`() =
        runTest {
            vault.put(ref, signedIn(1))
            val sessions = sessions()
            assertEquals("test-access-1", sessions.token())
            assertEquals("test-access-1", sessions.token(rejected = "test-access-0"), "a 401 on a replaced token")
            assertEquals(emptyList<String>(), tokens.refreshed)
        }

    @Test
    fun `the rejected token is renewed - marker on disk before the POST, new tokens on disk before they go out`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies +=
                {
                    val marker = assertInstanceOf(SessionRecord.Refreshing::class.java, vault.record(ref))
                    assertEquals("test-refresh-1", marker.tokens.refreshToken)
                    granted(2)
                }
            val sessions = sessions()
            assertEquals("test-access-2", sessions.token(rejected = "test-access-1"))
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
            assertEquals(listOf(TEST_CLIENT), tokens.clientIds)
            val saved = assertInstanceOf(SessionRecord.SignedIn::class.java, vault.record(ref)).tokens
            assertEquals(
                listOf("test-access-2", "test-refresh-2", "test-id-1"),
                listOf(saved.accessToken, saved.refreshToken, saved.idToken),
            )
            assertEquals(now to now + 3_600_000, saved.issuedAtMs to saved.expiresAtMs)
            assertEquals(PLAN_SCOPES, saved.scopes, "no scope in the response: the grant is unchanged")
            assertEquals(listOf("Refreshing", "SignedIn"), vault.written.map { it.javaClass.simpleName })
            assertEquals("test-access-2", sessions.token())
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `a token is due five minutes before it expires, or when the clock is before its issue`() =
        runTest {
            val issued = NOW_MS
            vault.put(ref, signedIn(1, issuedAtMs = issued, lifetimeS = 3600))
            val sessions = sessions()
            now = issued + 3_300_000 - 1
            assertEquals("test-access-1", sessions.token())
            now = issued + 3_300_000
            tokens.refreshReplies += { granted(2) }
            assertEquals("test-access-2", sessions.token(), "five minutes before expiry")
            now = NOW_MS - 1
            tokens.refreshReplies += { granted(3) }
            assertEquals("test-access-3", sessions.token(), "the clock went back past the issue")
            assertEquals(listOf("test-refresh-1", "test-refresh-2"), tokens.refreshed)
        }

    @Test
    fun `a short-lived token is due at half its lifetime, not on every request`() =
        runTest {
            vault.put(ref, signedIn(1, issuedAtMs = NOW_MS, lifetimeS = 60))
            val sessions = sessions()
            now = NOW_MS + 29_999
            assertEquals("test-access-1", sessions.token())
            now = NOW_MS + 30_000
            tokens.refreshReplies += { granted(2, lifetimeS = 60) }
            assertEquals("test-access-2", sessions.token())
            assertEquals("test-access-2", sessions.token())
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `the lifetime is expires_in on the device's clock, whatever the token claims`() =
        runTest {
            vault.put(ref, signedIn(1))
            val claimsExpiry =
                "test-access-" + b64("""{"alg":"none"}""") + "." + b64("""{"exp":${NOW_MS / 1000 + 10}}""")
            tokens.refreshReplies += { TokenReply.Granted(Grant(claimsExpiry, "test-refresh-2", null, 3600, null)) }
            val sessions = sessions()
            assertEquals(claimsExpiry, sessions.token(rejected = "test-access-1"))
            now += 1_800_000
            assertEquals(claimsExpiry, sessions.token(), "half an hour on, by expires_in it is not due")
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `an expiry past the end of time is the end of time`() =
        runTest {
            now = Long.MAX_VALUE - 1000
            vault.put(ref, signedIn(1, issuedAtMs = now - 2_000_000, lifetimeS = 1))
            tokens.refreshReplies += { granted(2) }
            assertEquals("test-access-2", sessions().token())
            val saved = assertInstanceOf(SessionRecord.SignedIn::class.java, vault.record(ref)).tokens
            assertEquals(Long.MAX_VALUE, saved.expiresAtMs)
        }

    @Test
    fun `callers waiting on one renewal share its one POST and its outcome`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { gate.await() }
            val sessions = sessions()
            val waiting = List(5) { async { sessions.token(rejected = "test-access-1") } }
            runCurrent()
            assertEquals(1, tokens.refreshed.size)
            gate.complete(granted(2))
            assertEquals(List(5) { "test-access-2" }, waiting.awaitAll())
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `callers waiting on one renewal share its failure, each with its own exception`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { gate.await() }
            val sessions = sessions()
            val waiting = List(3) { async { failure { sessions.token(rejected = "test-access-1") } } }
            runCurrent()
            gate.complete(TokenReply.Refused("refresh_token_reused", 400, null))
            val errors = waiting.awaitAll()
            errors.forEach { assertInstanceOf(ModelError.SignInExpired::class.java, it) }
            assertNotSame(errors[0], errors[1])
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `a waiter that stops waiting stops nothing - the next caller gets the same renewal`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { gate.await() }
            val sessions = sessions()
            val first = async { sessions.token(rejected = "test-access-1") }
            runCurrent()
            first.cancel()
            val second = async { sessions.token(rejected = "test-access-1") }
            runCurrent()
            gate.complete(granted(2))
            assertEquals("test-access-2", second.await())
            assertTrue(first.isCancelled)
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
            assertEquals("test-refresh-2", (vault.record(ref) as SessionRecord.SignedIn).tokens.refreshToken)
        }

    @Test
    fun `a marker that cannot be written sends nothing and changes nothing`() =
        runTest {
            vault.put(ref, signedIn(1))
            vault.failWrites = 1
            val sessions = sessions()
            assertEquals(
                "ChatGPT sign-in could not be saved; try again",
                failure {
                    sessions.token(rejected = "test-access-1")
                }.detail(),
            )
            assertEquals(emptyList<String>(), tokens.refreshed)
            assertEquals("test-access-1", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
            tokens.refreshReplies += { granted(2) }
            assertEquals(
                "test-access-2",
                sessions.token(rejected = "test-access-1"),
                "the disk is read again, then renewed",
            )
        }

    @Test
    fun `a refresh proven not sent keeps the tokens and clears the marker`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { TokenReply.NotSent }
            val sessions = sessions()
            assertInstanceOf(ModelError.Network::class.java, failure { sessions.token(rejected = "test-access-1") })
            assertEquals(listOf("Refreshing", "SignedIn"), vault.written.map { it.javaClass.simpleName })
            assertEquals("test-access-1", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
            assertEquals("test-access-1", sessions.token())
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `old tokens kept in memory go out only once the marker is cleared on disk`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies +=
                {
                    vault.failWrites = 2
                    TokenReply.NotSent
                }
            val sessions = sessions()
            failure { sessions.token(rejected = "test-access-1") }
            assertInstanceOf(SessionRecord.Refreshing::class.java, vault.record(ref))
            assertEquals("ChatGPT sign-in could not be saved; try again", failure { sessions.token() }.detail())
            assertEquals("test-access-1", sessions.token(), "written now")
            assertInstanceOf(SessionRecord.SignedIn::class.java, vault.record(ref))
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `an answer the server may have acted on ends the sign-in and keeps the registration`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { TokenReply.Unknown }
            val sessions = sessions()
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                failure { sessions.token(rejected = "test-access-1") },
            )
            val ended = assertInstanceOf(SessionRecord.NeedsSignIn::class.java, vault.record(ref))
            assertEquals(SignInReason.UNCERTAIN, ended.reason)
            assertEquals(TEST_CLIENT to "user-test-1", ended.registration.clientId to ended.registration.subject)
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                failure { sessions.token(rejected = "test-access-1") },
            )
            assertEquals(1, tokens.refreshed.size, "the refresh token is never sent again")
        }

    @Test
    fun `a renewal that fails part way leaves the marker, and the spent token is not sent again`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { throw BrokenEndpoint() }
            val shared = Job()
            val sessions = sessions(scope = CoroutineScope(backgroundScope.coroutineContext + shared))
            assertInstanceOf(BrokenEndpoint::class.java, broken { sessions.token(rejected = "test-access-1") })
            assertTrue(shared.isActive, "the scope the sessions were given goes on")
            assertInstanceOf(ModelError.SignInExpired::class.java, failure { sessions.token() })
            assertEquals(SignInReason.UNCERTAIN, (vault.record(ref) as SessionRecord.NeedsSignIn).reason)
            assertEquals(1, tokens.refreshed.size)
            shared.cancel()
        }

    @Test
    fun `the six ending codes end the sign-in as expired`() =
        runTest {
            val wrong =
                ENDING_CODES.filter { code ->
                    val other = FakeVault().also { it.put(ref, signedIn(1)) }
                    val endpoint = FakeTokens().also { it.refreshReplies += { TokenReply.Refused(code, 400, null) } }
                    val sessions =
                        ChatGptSessions(other, endpoint, { _, _, _, _ -> idCheck() }, {
                            REVOKE_URL
                        }, { now }, testScheduler.timeSource, backgroundScope)
                    val error = failure { sessions.secret(ref, SecretValue("test-access-1")) }
                    error !is ModelError.SignInExpired ||
                        (other.record(ref) as? SessionRecord.NeedsSignIn)?.reason != SignInReason.EXPIRED
                }
            assertEquals(emptyList<String>(), wrong)
            assertEquals(6, ENDING_CODES.size)
        }

    @Test
    fun `invalid_client, 429 and other refusals keep the tokens`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { TokenReply.Refused("invalid_client", 401, null) }
            tokens.refreshReplies += { TokenReply.Refused("slow_down", 429, 7000) }
            tokens.refreshReplies += { TokenReply.Refused("invalid_request", 400, null) }
            val sessions = sessions()
            assertEquals(
                "ChatGPT did not accept this app's sign-in client",
                failure {
                    sessions.token(rejected = "test-access-1")
                }.detail(),
            )
            // Each renewal that keeps the tokens pauses the next for 30 s.
            delay(30.seconds)
            val limited =
                assertInstanceOf(
                    ModelError.RateLimited::class.java,
                    failure { sessions.token(rejected = "test-access-1") },
                )
            assertEquals(7000L, limited.retryAfterMs)
            delay(30.seconds)
            val refused =
                assertInstanceOf(ModelError.Server::class.java, failure { sessions.token(rejected = "test-access-1") })
            assertEquals(400, refused.status)
            assertEquals("test-access-1", sessions.token())
            assertEquals(List(3) { "test-refresh-1" }, tokens.refreshed)
        }

    @Test
    fun `a renewal without plan use is saved and sends no Bearer`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2, scopes = setOf("openid", "offline_access")) }
            val sessions = sessions()
            assertInstanceOf(
                ModelError.PlanNotEligible::class.java,
                failure { sessions.token(rejected = "test-access-1") },
            )
            assertEquals("test-access-2", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
            assertInstanceOf(
                ModelError.PlanNotEligible::class.java,
                failure { sessions.token(rejected = "test-access-2") },
            )
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `an ID token a refresh brings is checked against the registration`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2, idToken = "test-id-2") }
            val sessions = sessions()
            assertEquals("test-access-2", sessions.token(rejected = "test-access-1"))
            val context = assertInstanceOf(IdTokenContext.Refresh::class.java, contexts.single())
            assertEquals(
                listOf<Any?>(TEST_CLIENT, "user-test-1", "nonce-test-1", TEST_REGISTRATION.authTime),
                listOf(context.clientId, context.subject, context.nonce, context.authTime),
            )
            assertEquals("test-id-2", (vault.record(ref) as SessionRecord.SignedIn).tokens.idToken)
        }

    @Test
    fun `an ID token that fails its check, or takes too long, ends the sign-in`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2, idToken = "test-id-2") }
            idCheck = { IdTokenCheck.Invalid(IdTokenProblem.SUBJECT) }
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                failure { sessions().token(rejected = "test-access-1") },
            )
            assertEquals(SignInReason.UNCERTAIN, (vault.record(ref) as SessionRecord.NeedsSignIn).reason)

            val slow = SecretRef("chatgpt-test-2")
            vault.put(slow, signedIn(1))
            tokens.refreshReplies += { granted(2, idToken = "test-id-2") }
            idCheck = { awaitCancellation() }
            val started = testScheduler.currentTime
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                failure {
                    sessions().secret(slow, SecretValue("test-access-1"))
                },
            )
            assertEquals(30_000L, testScheduler.currentTime - started, "cut at the verification limit")
            assertEquals(SignInReason.UNCERTAIN, (vault.record(slow) as SessionRecord.NeedsSignIn).reason)
        }

    @Test
    fun `after a restart, a refresh whose ID token has no nonce holds`() =
        runTest {
            val key = TestKey("key-1")
            val verifier = IdTokenVerifier(TEST_REGISTRATION.issuer) { if (it == "key-1") key.public else null }
            val claims =
                """{"iss":"${TEST_REGISTRATION.issuer}","aud":"${TEST_CLIENT.value}","sub":"user-test-1",""" +
                    """"exp":${now / 1000 + 3600},"iat":${now / 1000}}"""
            val idToken = key.sign("""{"alg":"RS256","kid":"key-1"}""", claims)
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2, idToken = idToken) }
            assertEquals("test-access-2", sessions(verifier).token(rejected = "test-access-1"))
            assertEquals(idToken, (vault.record(ref) as SessionRecord.SignedIn).tokens.idToken)
        }

    @Test
    fun `new tokens that cannot be saved are held in memory and never refreshed again`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies +=
                {
                    vault.failWrites = 4
                    granted(2)
                }
            val sessions = sessions()
            assertEquals(
                "ChatGPT sign-in could not be saved; try again",
                failure {
                    sessions.token(rejected = "test-access-1")
                }.detail(),
            )
            assertInstanceOf(SessionRecord.Refreshing::class.java, vault.record(ref))
            assertEquals(
                "ChatGPT sign-in could not be saved; try again",
                failure { sessions.token() }.detail(),
                "still not saved",
            )
            assertEquals("test-access-2", sessions.token(rejected = "test-access-1"), "saved now, then handed out")
            assertEquals("test-refresh-2", (vault.record(ref) as SessionRecord.SignedIn).tokens.refreshToken)
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `an ending that cannot be saved still ends the sign-in, and is saved later`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies +=
                {
                    vault.failWrites = 1
                    TokenReply.Refused("invalid_grant", 400, null)
                }
            val sessions = sessions()
            val ended = failure { sessions.token(rejected = "test-access-1") }
            assertInstanceOf(ModelError.SignInExpired::class.java, ended)
            assertInstanceOf(SessionRecord.Refreshing::class.java, vault.record(ref))
            vault.failWrites = 1
            assertInstanceOf(ModelError.SignInExpired::class.java, failure { sessions.token() }, "still not saved")
            val status = sessions.status(ref)
            assertEquals(SessionState.NEEDS_SIGN_IN to SignInReason.EXPIRED, status.state to status.signInReason)
            assertInstanceOf(ModelError.SignInExpired::class.java, failure { sessions.token() })
            assertEquals(SignInReason.EXPIRED, (vault.record(ref) as SessionRecord.NeedsSignIn).reason, "saved now")
            assertEquals(1, tokens.refreshed.size)
        }

    @Test
    fun `a refresh marker left by another run sets the tokens aside`() =
        runTest {
            vault.put(ref, SessionRecord.Refreshing(TEST_REGISTRATION, testTokens(1)))
            vault.failWrites = 1
            val sessions = sessions()
            assertInstanceOf(ModelError.SignInExpired::class.java, failure { sessions.token() })
            assertInstanceOf(SessionRecord.Refreshing::class.java, vault.record(ref), "not written yet")
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                failure { sessions.token(rejected = "test-access-1") },
            )
            assertEquals(SignInReason.UNCERTAIN, (vault.record(ref) as SessionRecord.NeedsSignIn).reason)
            assertEquals(emptyList<String>(), tokens.refreshed)
        }

    @Test
    fun `no Bearer goes out for a record not signed in with plan use`() =
        runTest {
            val records =
                mapOf(
                    "needs sign-in" to SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.EXPIRED),
                    "signing out" to SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-1"),
                    "signed out" to SessionRecord.SignedOut(TEST_REGISTRATION, revoked = true),
                    "no plan" to signedIn(1, scopes = setOf("openid")),
                )
            val seen =
                records.mapValues { (_, record) ->
                    vault.put(ref, record)
                    failure { sessions().token(rejected = "test-access-1") }.javaClass.simpleName
                }
            assertEquals(
                mapOf(
                    "needs sign-in" to "SignInExpired",
                    "signing out" to "SignInExpired",
                    "signed out" to "SignInExpired",
                    "no plan" to "PlanNotEligible",
                ),
                seen,
            )
            assertEquals(emptyList<String>(), tokens.refreshed)
        }

    @Test
    fun `a record that cannot be had gives a fixed reason, and one not readable now is read again`() =
        runTest {
            val sessions = sessions()
            assertEquals("ChatGPT sign-in not found; sign in again", failure { sessions.token() }.detail())
            vault.readFailure = VaultUnavailable("test: busy")
            assertEquals(
                "ChatGPT sign-in cannot be read right now; try again later",
                failure { sessions.token() }.detail(),
            )
            vault.readFailure = IOException("test: io")
            assertEquals(
                "ChatGPT sign-in cannot be read right now; try again later",
                failure { sessions.token() }.detail(),
            )
            val lost = "ChatGPT sign-in can no longer be read; sign in again"
            val gone = listOf(VaultLost("test: key gone"), VaultLost("test: key gone", IllegalStateException("test")))
            for (each in gone) {
                vault.readFailure = each
                assertEquals(lost, failure { sessions.token() }.detail())
            }
            vault.readFailure = null
            vault.putBytes(ref, "{}".toByteArray())
            assertEquals("ChatGPT sign-in can no longer be read; sign in again", failure { sessions.token() }.detail())
            vault.put(ref, signedIn(1))
            assertEquals("test-access-1", sessions.token())
            assertEquals(7, vault.reads)
        }
}

/** The fixed text after `authentication failed: `. */
internal fun ModelError.detail(): String = message.orEmpty().removePrefix("authentication failed: ")
