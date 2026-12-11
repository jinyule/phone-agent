@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.agent.Interceptors
import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.text
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * While the pause after a renewal that kept the tokens ([SessionLimits.renewRetry]) keeps a token
 * from going out, the error names what is left of the pause, rounded up to the millisecond; the
 * main loop's default retry waits that long, so a step outlasts the pause. Coroutine time.
 */
class ChatGptSessionsRetryWaitTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val disk = FakeVault()
    private val endpoint = FakeTokens()

    private fun TestScope.sessions(
        time: TimeSource.WithComparableMarks = testScheduler.timeSource,
        scope: CoroutineScope = backgroundScope,
    ) = ChatGptSessions(
        vault = disk,
        tokens = endpoint,
        idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
        revocation = { REVOKE_URL },
        clock = { NOW_MS + testScheduler.currentTime },
        time = time,
        scope = scope,
    )

    /** Tokens that expired a minute ago. */
    private fun expired(n: Int) = signedIn(n, issuedAtMs = NOW_MS - 61 * 60_000L)

    /** The token handed out, or the class of what was thrown and the wait it names. */
    private suspend fun waitOf(
        sessions: ChatGptSessions,
        rejected: String? = null,
    ): String =
        try {
            sessions.secret(ref, rejected?.let { SecretValue(it) }).value
        } catch (expected: ModelError) {
            "${expected::class.simpleName} ${expected.retryAfterMs}"
        }

    @Test
    fun `a renewal that did not go out names what is left of its pause, and the token goes out after it`() =
        runTest {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals("Network 30000", waitOf(sessions))
            delay(12_345)
            assertEquals("Network 17655", waitOf(sessions))
            delay(17_654)
            assertEquals("Network 1", waitOf(sessions), "1 ms before its end")
            assertEquals(listOf("test-refresh-1"), endpoint.refreshed)
            delay(1)
            assertEquals("test-access-2", waitOf(sessions))
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `a refused token kept by a renewal that did not go out names the pause too`() =
        runTest {
            disk.put(ref, signedIn(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            val sessions = sessions()
            assertEquals("test-access-1", waitOf(sessions))
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals("Network 30000", waitOf(sessions))
            delay(10_000)
            assertEquals("Network 20000", waitOf(sessions, "test-access-1"))
        }

    @Test
    fun `a 429 names the pause it set, which is never shorter than the least pause nor longer than the most`() =
        runTest {
            val asked = listOf(5_000L, null, 45_000L, 3_600_000L)
            val named =
                asked.map { retryAfterMs ->
                    val vault = FakeVault().apply { put(ref, expired(1)) }
                    val tokens = FakeTokens()
                    tokens.refreshReplies += { TokenReply.Refused("slow_down", 429, retryAfterMs) }
                    val sessions =
                        ChatGptSessions(
                            vault = vault,
                            tokens = tokens,
                            idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
                            revocation = { REVOKE_URL },
                            clock = { NOW_MS },
                            time = testScheduler.timeSource,
                            scope = backgroundScope,
                        )
                    val first = waitOf(sessions)
                    delay(5_000)
                    "$first, then ${waitOf(sessions)}"
                }
            val expected =
                listOf(
                    "RateLimited 30000, then RateLimited 25000",
                    "RateLimited 30000, then RateLimited 25000",
                    "RateLimited 45000, then RateLimited 40000",
                    "RateLimited 600000, then RateLimited 595000",
                )
            assertEquals(expected, named)
        }

    @Test
    fun `a pause whose kept tokens could not be saved is named too`() =
        runTest {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += {
                disk.failWrites = 1
                TokenReply.Refused("slow_down", 429, 5_000)
            }
            endpoint.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals("RateLimited 30000", waitOf(sessions))
            assertEquals(0, disk.failWrites, "the kept tokens were not saved")
            delay(10_000)
            assertEquals("RateLimited 20000", waitOf(sessions))
            delay(20_000)
            assertEquals("test-access-2", waitOf(sessions))
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `a client refusal names no wait`() =
        runTest {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.Refused("invalid_client", 401, null) }
            val sessions = sessions()
            assertEquals(List(3) { "Auth null" }, listOf(waitOf(sessions), waitOf(sessions), waitOf(sessions, "x")))
            assertEquals(listOf("test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `what is left of the pause is rounded up to the millisecond`() =
        runTest {
            val time = TestTimeSource()
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            val sessions = sessions(time)
            assertEquals("Network 30000", waitOf(sessions))
            time += 0.5.milliseconds
            assertEquals("Network 30000", waitOf(sessions), "29 999.5 ms left")
            time += 29_999.milliseconds
            assertEquals("Network 1", waitOf(sessions), "0.5 ms left")
        }

    @Test
    fun `a waiter that resumes after the pause is over names no wait left`() =
        runTest(timeout = 10.seconds) {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            val sessions = sessions()
            val callerScheduler = TestCoroutineScheduler()
            val callerJob = SupervisorJob()
            val callers = CoroutineScope(callerJob + StandardTestDispatcher(callerScheduler))
            val waiter = callers.async { waitOf(sessions) }
            try {
                callerScheduler.runCurrent()
                runCurrent()
                delay(31.seconds)
                callerScheduler.runCurrent()
                assertEquals("Network 0", withTimeout(5.seconds) { waiter.await() })
            } finally {
                callerJob.cancel()
                callerScheduler.runCurrent()
                withTimeout(5.seconds) { callerJob.join() }
            }
        }

    @Test
    fun `the main loop's default retry outlasts a renewal that did not go out`() =
        runTest(timeout = 15.seconds) {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(2) }
            assertEquals(retriedOnce(ModelErrorKind.NETWORK), steps())
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `the main loop's default retry outlasts the pause a 429 set, not the shorter wait it asked`() =
        runTest(timeout = 15.seconds) {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.Refused("slow_down", 429, 5_000) }
            endpoint.refreshReplies += { granted(2) }
            assertEquals(retriedOnce(ModelErrorKind.RATE_LIMITED), steps())
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `the main loop's default retry outlasts the pause of a refused token`() =
        runTest(timeout = 15.seconds) {
            disk.put(ref, signedIn(1))
            endpoint.refreshReplies += { TokenReply.NotSent }
            endpoint.refreshReplies += { granted(2) }
            val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try {
                val sessions = sessions(scope = scope)
                assertEquals("test-access-1", waitOf(sessions))
                sessions.refused(ref, SecretValue("test-access-1"))
                assertEquals(retriedOnce(ModelErrorKind.NETWORK), steps(sessions))
            } finally {
                withTimeout(2.seconds) { scope.coroutineContext.job.cancelAndJoin() }
            }
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), endpoint.refreshed)
        }

    @Test
    fun `a pause longer than the main loop waits fails the step at once, and a client refusal is not retried`() =
        runTest(timeout = 15.seconds) {
            disk.put(ref, expired(1))
            endpoint.refreshReplies += { TokenReply.Refused("slow_down", 429, 3_600_000) }
            assertEquals(failedAtOnce(ModelErrorKind.RATE_LIMITED to 600_000L), steps())
            disk.put(ref, expired(3))
            endpoint.refreshReplies += { TokenReply.Refused("invalid_client", 401, null) }
            assertEquals(failedAtOnce(ModelErrorKind.AUTH to null), steps())
            assertEquals(listOf("test-refresh-1", "test-refresh-3"), endpoint.refreshed)
        }

    @Test
    fun `a wait is what is left of the pause, rounded up to the millisecond`() {
        val left =
            listOf(
                1.nanoseconds,
                1.milliseconds,
                1.milliseconds + 1.nanoseconds,
                30.seconds,
                Duration.ZERO,
                -1.nanoseconds,
                -5.seconds,
            )
        assertEquals(listOf(1L, 1L, 2L, 30_000L, 0L, 0L, 0L), left.map(::waitMs))
    }

    /** One failure of [kind] naming 30 s, retried 30 s later, and the turn completed. */
    private fun retriedOnce(kind: ModelErrorKind) =
        Steps(listOf(kind to 30_000L), listOf(30_000L), listOf(0L, 30_000L), TurnEndReason.COMPLETED)

    /** One [failure] (its kind and named wait), not retried: the turn failed. */
    private fun failedAtOnce(failure: Pair<ModelErrorKind, Long?>) =
        Steps(listOf(failure), emptyList(), listOf(0L), TurnEndReason.FAILED)

    /** What a step came to: each failure's kind and named wait, each retry's wait, the model's calls, its end. */
    private data class Steps(
        val failed: List<Pair<ModelErrorKind, Long?>>,
        val retriedAfter: List<Long>,
        val calledAt: List<Long>,
        val end: TurnEndReason,
    )

    /**
     * Runs one step of a main loop with the default interceptors whose model sends only once
     * [sessions] hands out a token for the test ref, from now on in coroutine time, till its turn
     * ended: the loop is idle after a failure, done after an answer.
     */
    private suspend fun TestScope.steps(sessions: ChatGptSessions? = null): Steps {
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        val start = currentTime
        val calledAt = mutableListOf<Long>()
        val issuing = sessions ?: sessions(scope = scope)
        val model =
            FakeChatModel().apply {
                repeat(RETRIES + 1) {
                    then { _, _ ->
                        calledAt += currentTime - start
                        issuing.secret(ref, null)
                        ChatResponse(listOf(Part.Text("test-answer")), StopReason.END_TURN)
                    }
                }
            }
        val harness = LoopHarness(this, model = model, interceptors = Interceptors())
        try {
            val loop = harness.start()
            loop.followup(text("test-input"))
            runCurrent()
            withTimeout(2.minutes) { loop.phase.first { it == Phase.Idle || it == Phase.Done } }
            val events = harness.events()
            return Steps(
                events.filterIsInstance<AssistantAttempt>().map { it.error to it.retryAfterMs },
                events.filterIsInstance<RequestRetry>().map { it.delayMs },
                calledAt,
                events.filterIsInstance<TurnEnded>().single().reason,
            )
        } finally {
            val driver = harness.loopScope.coroutineContext.job
            withTimeout(2.seconds) { driver.cancelAndJoin() }
            withTimeout(2.seconds) { scope.coroutineContext.job.cancelAndJoin() }
        }
    }

    private companion object {
        const val RETRIES = 5
    }
}
