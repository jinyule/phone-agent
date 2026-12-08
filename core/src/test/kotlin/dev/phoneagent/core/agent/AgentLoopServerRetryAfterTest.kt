@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The default retry waits a server error's retry-after like any other (phase1 §3.8 `RetryInterceptor`). */
class AgentLoopServerRetryAfterTest {
    @Test
    fun `a server error's retry-after is the wait before the retry`() =
        runTest {
            val model =
                FakeChatModel()
                    .fails(ModelError.Server(503, "unavailable", retryAfterMs = 4_000))
                    .answers("ok")
            val harness = LoopHarness(this, model, interceptors = Interceptors())
            val loop = harness.start()
            loop.followup(text("go"))
            loop.awaitPhase(Phase.Done)

            val events = harness.events()
            assertEquals(4_000, currentTime, "waited exactly the server's retry-after")
            assertEquals(listOf(RequestRetry(2, 4_000, ModelErrorKind.SERVER)), events.only<RequestRetry>())
            assertEquals(listOf(4_000L), events.only<AssistantAttempt>().map { it.retryAfterMs })
            assertEquals(2, events.only<AssistantMessage>().single().attempt)
        }

    @Test
    fun `a server error whose retry-after is past the cap fails the turn at once`() =
        runTest {
            val past = RetryInterceptor.DEFAULT_MAX_RETRY_AFTER_MS + 1
            val model =
                FakeChatModel()
                    .fails(ModelError.Server(503, "unavailable", retryAfterMs = past))
                    .answers("never sent")
            val harness = LoopHarness(this, model, interceptors = Interceptors())
            val loop = harness.start()
            loop.followup(text("go"))
            advanceUntilIdle()

            val events = harness.events()
            assertEquals(emptyList<RequestRetry>(), events.only<RequestRetry>(), "not retried")
            assertEquals(1, model.started.value, "one request only")
            assertEquals(0, currentTime, "no wait at all")
            assertEquals(listOf(past), events.only<AssistantAttempt>().map { it.retryAfterMs })
            assertEquals(TurnEndReason.FAILED, events.only<TurnEnded>().single().reason)
        }
}
