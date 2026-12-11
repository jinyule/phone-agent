@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * After a renewal that kept the tokens, [ChatGptSessions] starts no other renewal of them for a
 * while ([SessionLimits.renewRetry]); a token due only by its expiry still goes out meanwhile.
 * Both clocks run in coroutine time.
 */
class ChatGptSessionsRenewPauseTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val disk = FakeVault()
    private val endpoint = FakeTokens()

    private fun TestScope.sessions(
        vault: FakeVault = disk,
        tokens: FakeTokens = endpoint,
    ) = ChatGptSessions(
        vault = vault,
        tokens = tokens,
        idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
        revocation = { REVOKE_URL },
        clock = { NOW_MS + testScheduler.currentTime },
        time = testScheduler.timeSource,
        scope = backgroundScope,
    )

    /** Tokens issued 58 minutes ago for an hour: within the 5-minute margin, usable for 2 more minutes. */
    private fun TestScope.due(n: Int) = signedIn(n, issuedAtMs = NOW_MS + testScheduler.currentTime - 58 * 60_000L)

    @Test
    fun `a due token still goes out after a renewal that kept the tokens, with no POST till the pause is over`() =
        runTest {
            disk.put(ref, due(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { TokenReply.Refused("slow_down", 429, 60_000) }
            endpoint.refreshReplies += { TokenReply.Refused("slow_down", 429, 60_000) }
            endpoint.refreshReplies += { TokenReply.Refused("invalid_client", 401, null) }
            val sessions = sessions()
            assertEquals(List(4) { "test-access-1" }, List(4) { handOut(sessions) })
            assertEquals(listOf("test-refresh-1"), endpoint.refreshed)
            assertEquals(0L, testScheduler.currentTime)
            assertInstanceOf(SessionRecord.SignedIn::class.java, disk.record(ref))
        }

    @Test
    fun `once the pause is over the next hand-out renews`() =
        runTest {
            disk.put(ref, due(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals("test-access-1", handOut(sessions))
            delay(30.seconds - 1.milliseconds)
            assertEquals("test-access-1", handOut(sessions))
            assertEquals(1, endpoint.refreshed.size, "not before the pause is over")
            delay(1.milliseconds)
            assertEquals("test-access-2", handOut(sessions))
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `the pause is the configured one, or what a 429 asked within the limits`() =
        runTest {
            val cases: Map<String, Pair<TokenReply, Duration>> =
                linkedMapOf(
                    "not sent" to (TokenReply.NotSent to 30.seconds),
                    "refused" to (TokenReply.Refused("invalid_request", 400, null) to 30.seconds),
                    "invalid_client" to (TokenReply.Refused("invalid_client", 401, null) to 30.seconds),
                    "429 asking nothing" to (TokenReply.Refused("slow_down", 429, null) to 30.seconds),
                    "429 asking 45 s" to (TokenReply.Refused("slow_down", 429, 45_000) to 45.seconds),
                    "429 asking 5 s" to (TokenReply.Refused("slow_down", 429, 5_000) to 30.seconds),
                    "429 asking an hour" to (TokenReply.Refused("slow_down", 429, 3_600_000) to 10.minutes),
                )
            val posts =
                cases.mapValues { (_, case) ->
                    val (reply, pause) = case
                    val vault = FakeVault().also { it.put(ref, due(1)) }
                    val tokens = FakeTokens()
                    tokens.refreshReplies += { reply }
                    tokens.refreshReplies += { granted(2) }
                    val sessions = sessions(vault, tokens)
                    handOut(sessions)
                    delay(pause - 1.milliseconds)
                    handOut(sessions)
                    val before = tokens.refreshed.size
                    delay(1.milliseconds)
                    val after = handOut(sessions)
                    listOf<Any>(before, tokens.refreshed.size, after)
                }
            assertEquals(cases.mapValues { listOf<Any>(1, 2, "test-access-2") }, posts, "POSTs before and at its end")
        }

    @Test
    fun `a token that expires during the pause is not handed out, and nothing is sent for it`() =
        runTest {
            // Expires 20 s from now, within the 30 s pause.
            disk.put(ref, signedIn(1, issuedAtMs = NOW_MS - 1.hours.inWholeMilliseconds + 20_000))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals("test-access-1", handOut(sessions))
            delay(20.seconds - 1.milliseconds)
            assertEquals("test-access-1", handOut(sessions), "usable to its last millisecond")
            delay(1.milliseconds)
            assertEquals(NOT_SENT, failure { sessions.secret(ref, null) }.message)
            assertEquals(1, endpoint.refreshed.size)
            delay(10.seconds)
            assertEquals("test-access-2", handOut(sessions))
        }

    @Test
    fun `a token issued ahead of the clock is not handed out during the pause either`() =
        runTest {
            // Due at once: the clock is a minute before its issue.
            disk.put(ref, signedIn(1, issuedAtMs = NOW_MS + 60_000))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals("Network: $NOT_SENT", handOut(sessions))
            assertEquals("Network: $NOT_SENT", handOut(sessions), "nothing is sent for it")
            assertEquals(1, endpoint.refreshed.size)
            delay(30.seconds)
            assertEquals("test-access-2", handOut(sessions))
        }

    @Test
    fun `after invalid_client the tokens are kept but not handed out, and renewed again after the pause`() =
        runTest {
            disk.put(ref, due(1))
            endpoint.refreshReplies += { TokenReply.Refused("invalid_client", 401, null) }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            val errors = List(2) { failure { sessions.secret(ref, null) }.detail() }
            assertEquals(List(2) { "ChatGPT did not accept this app's sign-in client" }, errors)
            assertEquals(SessionState.SIGNED_IN, sessions.status(ref).state, "the sign-in does not end")
            assertEquals("test-access-1", (disk.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
            assertEquals(1, endpoint.refreshed.size)
            delay(30.seconds)
            assertEquals("test-access-2", handOut(sessions))
        }

    @Test
    fun `callers that rejected the kept token get the renewal's failure, the others the token`() =
        runTest {
            // Not due by its expiry: renewed for the rejection only.
            disk.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            endpoint.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            val sessions = sessions()
            val rejecting = async { failure { sessions.secret(ref, SecretValue("test-access-1")) } }
            runCurrent()
            val other = async { handOut(sessions) }
            val older = async { handOut(sessions, "test-access-0") }
            runCurrent()
            gate.complete(TokenReply.Refused("slow_down", 429, 45_000))
            assertInstanceOf(ModelError.RateLimited::class.java, withTimeout(5.seconds) { rejecting.await() })
            assertEquals("test-access-1", withTimeout(5.seconds) { other.await() })
            assertEquals("test-access-1", withTimeout(5.seconds) { older.await() })
            val again =
                assertInstanceOf(
                    ModelError.RateLimited::class.java,
                    failure { sessions.secret(ref, SecretValue("test-access-1")) },
                    "rejected again during the pause",
                )
            assertEquals(45_000L, again.retryAfterMs)
            assertEquals(listOf("test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `a renewal that kept the tokens but could not save them hands out nothing until they are on disk`() =
        runTest {
            disk.put(ref, due(1))
            endpoint.refreshReplies +=
                {
                    disk.failWrites = 1
                    TokenReply.NotSent
                }
            val sessions = sessions()
            assertEquals(NOT_SENT, failure { sessions.secret(ref, null) }.message)
            assertInstanceOf(SessionRecord.Refreshing::class.java, disk.record(ref), "the marker is still on disk")
            assertEquals("test-access-1", handOut(sessions), "written first, during the pause")
            assertInstanceOf(SessionRecord.SignedIn::class.java, disk.record(ref))
            assertEquals(1, endpoint.refreshed.size)
        }

    @Test
    fun `the pause holds only while its token is the current one`() =
        runTest {
            disk.put(ref, due(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(3) }
            val sessions = sessions()
            assertEquals("test-access-1", handOut(sessions))
            assertEquals(Commit.DONE, sessions.commit(ref, signedIn(2), returning = true))
            assertEquals("test-access-3", handOut(sessions, "test-access-2"), "renewed at once")
            assertEquals(listOf("test-refresh-1", "test-refresh-2"), endpoint.refreshed)
        }

    @Test
    fun `a client refusal holds during the pause for every caller, whether its token is due or not`() =
        runTest(timeout = 10.seconds) {
            // Not due by its expiry: renewed for the rejection only.
            disk.put(ref, signedIn(1))
            endpoint.refreshReplies += { TokenReply.Refused("invalid_client", 401, null) }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals(CLIENT, handOut(sessions, "test-access-1"))
            assertEquals(CLIENT, handOut(sessions), "not due by its expiry")
            assertEquals(CLIENT, handOut(sessions, "test-access-0"), "an earlier token rejected")
            assertEquals(listOf("test-refresh-1"), endpoint.refreshed)
            delay(30.seconds)
            assertEquals("test-access-1", handOut(sessions), "after the pause a token not due goes out")
            assertEquals("test-access-2", handOut(sessions, "test-access-1"))
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `a client refusal reaches callers waiting on its renewal and callers after it alike`() =
        runTest(timeout = 10.seconds) {
            disk.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            endpoint.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            val sessions = sessions()
            val rejecting = async { handOut(sessions, "test-access-1") }
            runCurrent()
            val during = async { handOut(sessions) }
            runCurrent()
            gate.complete(TokenReply.Refused("invalid_client", 401, null))
            assertEquals(CLIENT, withTimeout(5.seconds) { rejecting.await() })
            assertEquals(CLIENT, withTimeout(5.seconds) { during.await() }, "a waiter of that renewal")
            assertEquals(CLIENT, handOut(sessions), "a caller after it, in the pause")
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals(CLIENT, handOut(sessions), "and once the token was refused")
            assertEquals(listOf("test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `a sign-out begun during a renewal that keeps the tokens hands out nothing`() =
        runTest {
            disk.put(ref, due(1))
            val gate = CompletableDeferred<TokenReply>()
            endpoint.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            endpoint.revokeReplies += { Revoked.CONFIRMED }
            val sessions = sessions()
            val waiter = async { failure { sessions.secret(ref, null) } }
            runCurrent()
            val signOut = async { sessions.signOut(ref) }
            runCurrent()
            gate.complete(TokenReply.NotSent)
            assertInstanceOf(ModelError.SignInExpired::class.java, withTimeout(5.seconds) { waiter.await() })
            assertEquals(SignOutResult.CONFIRMED, withTimeout(5.seconds) { signOut.await() })
            assertEquals(listOf("test-refresh-1"), endpoint.revoked)
        }

    private companion object {
        const val NOT_SENT = "network: ChatGPT sign-in could not be renewed: the request did not go out"
        const val CLIENT = "Auth: authentication failed: ChatGPT did not accept this app's sign-in client"
    }
}

/**
 * The token [sessions] hands out for the test ref when [rejected] was refused, or the class and message
 * of what it threw, so that a failed hand-out fails the assertion on it.
 */
private suspend fun handOut(
    sessions: ChatGptSessions,
    rejected: String? = null,
): String =
    try {
        sessions.secret(SecretRef("chatgpt-test-1"), rejected?.let { SecretValue(it) }).value
    } catch (expected: ModelError) {
        "${expected::class.simpleName}: ${expected.message}"
    }
