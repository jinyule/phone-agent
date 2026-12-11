@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.TEST_WIRE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** One model request's total deadline ([completeWithin]), in virtual time. */
class RequestDeadlineTest {
    private val request =
        ChatRequest(
            system = listOf(PromptBlock("identity", "You drive a phone.")),
            tools = emptyList(),
            messages = emptyList(),
            wire = TEST_WIRE,
        )

    /** A reply that never ends: the server only keeps the stream alive, which no read timeout notices. */
    private suspend fun keptAlive(): Nothing {
        while (true) delay(KEEP_ALIVE_MS)
    }

    /**
     * How [completeWithin] ended: its reply, the [ModelError] it threw, or the cancellation it ended
     * with, taken as a value so that the cells assert what it was instead of ending on it.
     */
    private suspend fun TestScope.outcome(
        model: FakeChatModel,
        deadlineMs: Long,
    ): Any {
        val ended = CompletableDeferred<Any>()
        val call =
            backgroundScope.launch {
                ended.complete(
                    try {
                        model.completeWithin(deadlineMs, request) {}
                    } catch (failed: ModelError) {
                        failed
                    },
                )
            }
        call.invokeOnCompletion { cause -> cause?.let(ended::complete) }
        return ended.await()
    }

    @Test
    fun `a stream that only keeps alive fails as a network error at the deadline`() =
        runTest {
            val model = FakeChatModel().then { _, _ -> keptAlive() }
            var endedAt = -1L
            // The test's own limit lies past the deadline: without one, the call never ends.
            val outcome =
                withTimeoutOrNull(DEADLINE_MS + 1) { outcome(model, DEADLINE_MS).also { endedAt = currentTime } }
            assertNotNull(outcome, "the request did not end at its deadline")
            assertFalse(outcome is CancellationException, "the deadline's timeout left as a cancellation: $outcome")
            assertTrue(outcome is ModelError.Network, "not the deadline's network error: $outcome")
            assertEquals("network: model request passed its 60000 ms deadline", (outcome as ModelError).message)
            assertEquals(DEADLINE_MS, endedAt, "ended at the deadline exactly")
        }

    @Test
    fun `a reply that ends before the deadline is returned as it is`() =
        runTest {
            val reply = ChatResponse(listOf(Part.Text("ok")), StopReason.END_TURN)
            val model =
                FakeChatModel().then { _, _ ->
                    delay(DEADLINE_MS - 1)
                    reply
                }
            assertEquals(reply, outcome(model, DEADLINE_MS))
            assertEquals(DEADLINE_MS - 1, currentTime)
        }

    @Test
    fun `without a deadline a reply may take as long as it takes`() =
        runTest {
            val reply = ChatResponse(listOf(Part.Text("ok")), StopReason.END_TURN)
            val model =
                FakeChatModel().then { _, _ ->
                    delay(LoopConfig.MAX_MODEL_REQUEST_DEADLINE_MS + 1)
                    reply
                }
            assertEquals(reply, model.completeWithin(null, request) {})
            assertEquals(LoopConfig.MAX_MODEL_REQUEST_DEADLINE_MS + 1, currentTime)
        }

    @Test
    fun `an error of the model before the deadline is its own`() =
        runTest {
            val error = ModelError.Server(502, "bad gateway")
            val model = FakeChatModel().fails(error)
            assertEquals(error, outcome(model, DEADLINE_MS))
        }

    @Test
    fun `the caller's cancellation before the deadline stays the caller's cancellation`() =
        runTest {
            val model = FakeChatModel().then { _, _ -> keptAlive() }
            val ended = CompletableDeferred<Throwable>()
            val call =
                launch {
                    try {
                        model.completeWithin(DEADLINE_MS, request) {}
                    } catch (failed: ModelError) {
                        ended.complete(failed)
                    }
                }
            // A cancellation ends the job with it; anything the call threw instead came first.
            call.invokeOnCompletion { cause -> ended.complete(cause ?: AssertionError("the call returned")) }
            advanceTimeBy(DEADLINE_MS - 1)
            runCurrent()
            call.cancel(CancellationException("the user stopped the task"))
            call.join()
            val seen = ended.await()
            assertTrue(seen is CancellationException, "a cancellation, not $seen")
            assertFalse(seen is TimeoutCancellationException, "not a timeout: $seen")
            assertEquals("the user stopped the task", seen.message)
            assertEquals(DEADLINE_MS - 1, currentTime)
        }

    private companion object {
        const val DEADLINE_MS = 60_000L
        const val KEEP_ALIVE_MS = 1_000L
    }
}
