@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * A run resumed after a stop in this process (`afterStop`) drops the input queued before that
 * stop, in both queues, as the stop's own shutdown does: also when that stop was given up at its
 * deadline and recorded nothing. The clearing is recorded after `session/resumed`, before any new
 * input, and the dropped input reaches no request. Resumed without it (after the process ended,
 * the log as a crash leaves it), queued input stays queued and runs. Bounded: the stuck tool's gate
 * opens in a finally, followed by a bounded join.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopResumeAfterStopTest {
    /** A loop whose tool hangs past a stop's deadline, with [queue] adding input before the stop. */
    private suspend fun TestScope.givenUp(
        gate: CompletableDeferred<Unit>,
        queue: (AgentLoop) -> Unit,
    ): LoopHarness {
        val entered = CompletableDeferred<Unit>()
        val tool =
            FakeTool("tap", RiskClass.WRITE, timeoutMs = 3_600_000) { _, _ ->
                entered.complete(Unit)
                withContext(NonCancellable) { gate.await() }
                ToolResult.ok("点了")
            }
        val model = FakeChatModel().calls(call("c1", "tap")).answers("好了").answers("又好了")
        val harness = LoopHarness(this, model, tools = listOf(tool), config = LoopConfig(stopDeadlineMs = DEADLINE))
        val old = harness.start()
        old.followup(text("点一下"))
        entered.await()
        runCurrent()
        queue(old)
        runCurrent()
        old.stop(StopCause.USER)
        advanceTimeBy(DEADLINE)
        runCurrent()
        assertEquals(StopEnding.GIVEN_UP, old.ending, "the stop was given up, its shutdown recorded nothing")
        return harness
    }

    /** Resumes the task ([afterStop]), sends a new followup; returns the events from the resume on. */
    private suspend fun TestScope.resumed(
        harness: LoopHarness,
        afterStop: Boolean,
    ): List<SessionEvent> {
        val before = harness.events().size
        val next = harness.resume(afterStop)
        runCurrent()
        assertEquals(1, harness.model.requests.size, "nothing runs before new input")
        next.followup(text("新的"))
        runCurrent()
        assertEquals(Phase.Done, next.phase.value)
        return harness.events().drop(before)
    }

    /** The `inbox/spliced` records after `session/resumed` and before the first one adding input. */
    private fun List<SessionEvent>.clearings(): List<InboxSpliced> {
        val resumedAt = indexOfFirst { it is SessionResumed }
        val inputAt = indexOfFirst { it is InboxSpliced && it.added.isNotEmpty() }
        return subList(resumedAt, inputAt).only()
    }

    private fun LoopHarness.sent(mark: String): Boolean = model.requests.any { mark in it.toString() }

    @Test
    fun `a followup queued before a stop given up does not run in the run resumed after it`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val harness = givenUp(gate) { it.followup(text(QUEUED)) }
            harness.releasing(gate) {
                val after = resumed(harness, afterStop = true)
                assertEquals(listOf(InboxSpliced(InboxQueue.NEXT_TURN, removed = 1)), after.clearings())
                assertFalse(harness.sent(QUEUED), "the queued followup reached no request")
                assertTrue(harness.sent("新的"), "the new followup ran")
                assertEquals(2, harness.model.requests.size)
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a steer queued before a stop given up does not reach the run resumed after it`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val harness = givenUp(gate) { it.steer(text(QUEUED)) }
            harness.releasing(gate) {
                val after = resumed(harness, afterStop = true)
                assertEquals(listOf(InboxSpliced(InboxQueue.NEXT_STEP, removed = 1)), after.clearings())
                assertFalse(harness.sent(QUEUED), "the queued steer reached no request")
                assertTrue(harness.sent("新的"), "the new followup ran")
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a run resumed after the process ended keeps the input queued before the stop`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val harness =
                givenUp(gate) {
                    it.followup(text(QUEUED))
                    it.steer(text(STEERED))
                }
            harness.releasing(gate) {
                val after = resumed(harness, afterStop = false)
                assertEquals(emptyList<InboxSpliced>(), after.clearings(), "nothing cleared")
                assertTrue(harness.sent(QUEUED), "the queued followup ran")
                assertTrue(harness.sent(STEERED), "the queued steer ran")
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a run resumed after a stop that ended in time records no clearing`() =
        runTest(timeout = TIMEOUT) {
            val harness = LoopHarness(this, FakeChatModel().answers("好了"))
            val old = harness.start()
            runCurrent()
            old.stop(StopCause.USER)
            runCurrent()
            assertEquals(StopEnding.CLOSED, old.ending)
            val before = harness.events().size
            val next = harness.resume(afterStop = true)
            runCurrent()
            next.followup(text("新的"))
            runCurrent()
            val after = harness.events().drop(before)
            assertEquals(emptyList<InboxSpliced>(), after.clearings(), "the stop cleared the queues itself")
            assertEquals(Phase.Done, next.phase.value)
        }

    private companion object {
        const val DEADLINE = 100L
        const val QUEUED = "排队的命令"
        const val STEERED = "排队的插话"
        val TIMEOUT = 10.seconds
    }
}
