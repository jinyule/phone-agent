@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

/**
 * A step's model request ends at `LoopConfig.modelRequestDeadlineMs` as a retryable network
 * error; a steer or a stop before it stays what it is (phase1 §3.8). Every wait of these tests has
 * its own limit in virtual time, past the deadline: a request that is never cut off fails an
 * assertion instead of keeping the test running.
 */
class AgentLoopRequestDeadlineTest {
    private val config = LoopConfig(modelRequestDeadlineMs = DEADLINE_MS)

    /** A reply that never ends: the server only keeps the stream alive. */
    private suspend fun keptAlive(): Nothing {
        while (true) delay(KEEP_ALIVE_MS)
    }

    @Test
    fun `a request kept alive past the deadline fails as a network error and is retried`() =
        runTest {
            val model = FakeChatModel().then { _, _ -> keptAlive() }.answers("ok")
            val harness = LoopHarness(this, model, config = config, interceptors = Interceptors())
            val loop = harness.start()
            loop.followup(text("go"))
            var failedAt = -1L
            val attempt =
                withTimeoutOrNull(DEADLINE_MS + 1) {
                    loop.awaitRecorded<AssistantAttempt>().also { failedAt = currentTime }
                }
            assertNotNull(attempt, "the request was not cut off at its deadline")
            assertEquals(
                AssistantAttempt(1, ModelErrorKind.NETWORK, "network: model request passed its 60000 ms deadline"),
                attempt,
            )
            assertEquals(DEADLINE_MS, failedAt)

            assertNotNull(withTimeoutOrNull(LIMIT_MS) { loop.awaitPhase(Phase.Done) }, "the retry did not answer")
            val events = harness.events()
            assertEquals(listOf(ModelErrorKind.NETWORK), events.only<RequestRetry>().map { it.error })
            assertEquals(2, events.only<AssistantMessage>().single().attempt)
        }

    @Test
    fun `a reply just within the deadline is not cut off`() =
        runTest {
            val model = FakeChatModel().answersAfter(DEADLINE_MS - 1, "ok")
            val harness = LoopHarness(this, model, config = config)
            val loop = harness.start()
            loop.followup(text("go"))
            assertNotNull(withTimeoutOrNull(LIMIT_MS) { loop.awaitPhase(Phase.Done) }, "the reply was not taken")
            val events = harness.events()
            assertEquals(emptyList<AssistantAttempt>(), events.only<AssistantAttempt>())
            assertEquals(1, events.only<AssistantMessage>().single().attempt)
        }

    @Test
    fun `a steer just before the deadline still restarts the request with the steer`() =
        runTest {
            val model = FakeChatModel().then { _, _ -> keptAlive() }.answers("ok")
            val harness = LoopHarness(this, model, config = config)
            val loop = harness.start()
            loop.followup(text("go"))
            advanceTimeBy(DEADLINE_MS - 1)
            runCurrent()
            loop.steer(text("换个办法"))
            assertNotNull(withTimeoutOrNull(LIMIT_MS) { loop.awaitPhase(Phase.Done) }, "the steer was not taken")

            val events = harness.events()
            assertEquals(emptyList<AssistantAttempt>(), events.only<AssistantAttempt>(), "no failed attempt")
            assertEquals(2, model.requests.size)
            assertEquals(
                Part.Text("换个办法"),
                model.requests[1]
                    .messages
                    .last()
                    .parts
                    .single(),
            )
        }

    @Test
    fun `a stop just before the deadline stops the task without a failed attempt`() =
        runTest {
            val model = FakeChatModel().then { _, _ -> keptAlive() }
            val harness = LoopHarness(this, model, config = config, interceptors = Interceptors())
            val loop = harness.start()
            loop.followup(text("go"))
            advanceTimeBy(DEADLINE_MS - 1)
            runCurrent()
            loop.stop(StopCause.USER)
            assertEquals(Phase.Stopped(StopCause.USER), withTimeoutOrNull(LIMIT_MS) { loop.awaitStopped() })
            assertEquals(emptyList<AssistantAttempt>(), harness.events().only<AssistantAttempt>())
            assertEquals(1, model.requests.size)
        }

    private companion object {
        const val DEADLINE_MS = 60_000L
        const val KEEP_ALIVE_MS = 1_000L

        /** Longer than the deadline plus the default retry's longest backoff. */
        const val LIMIT_MS = 2 * DEADLINE_MS
    }
}
