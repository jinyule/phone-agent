@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * A runtime ends once: its shutdown and the stop deadline each claim the end, and only the first
 * one acts (shows [Phase.Stopped]; the deadline also fences the log). The other does nothing, also
 * when both come at the same instant. Bounded: a wait left hanging fails the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopStopEndingTest {
    /** An idle loop with a [DEADLINE] whose closing log runs [closing] first. */
    private suspend fun TestScope.idle(closing: suspend () -> Unit): Pair<LoopHarness, AgentLoop> {
        val harness = LoopHarness(this, config = LoopConfig(stopDeadlineMs = DEADLINE))
        val loop = harness.start()
        advanceUntilIdle()
        harness.storage.beforeClose = closing
        return harness to loop
    }

    @Test
    fun `a shutdown that ends before the deadline ends the runtime, and the deadline then does nothing`() =
        runTest(timeout = TIMEOUT) {
            val (harness, loop) = idle { delay(DEADLINE - 1) }
            val from = currentTime
            loop.stop(StopCause.USER)
            advanceTimeBy(DEADLINE - 1)
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
            assertEquals(StopEnding.CLOSED, loop.ending)

            advanceTimeBy(from + DEADLINE * 2 - currentTime)
            runCurrent()
            assertEquals(StopEnding.CLOSED, loop.ending, "the deadline found the end claimed")
            assertEquals(TaskStopped(StopCause.USER), harness.events().last())
            assertEquals(0, harness.storage.openAppenders)
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a shutdown that ends at the deadline's instant, before the deadline runs, keeps the end it claimed`() =
        runTest(timeout = TIMEOUT) {
            // The close returns at the deadline in the timer's own turn, before the deadline's wait
            // runs again; that wait then finds its time out and the end already claimed.
            val (harness, loop) = idle { delay(DEADLINE) }
            loop.stop(StopCause.USER)
            runCurrent()
            assertNull(loop.ending, "still stopping")
            advanceTimeBy(DEADLINE)
            runCurrent()
            assertEquals(StopEnding.CLOSED, loop.ending)
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)

            advanceUntilIdle()
            assertEquals(StopEnding.CLOSED, loop.ending, "the deadline that ran next did nothing")
            assertEquals(TaskStopped(StopCause.USER), harness.events().last())
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a deadline that runs first at the instant the shutdown ends keeps the end it claimed`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val (harness, loop) = idle { gate.await() }
            val from = currentTime
            loop.stop(StopCause.USER)
            runCurrent()
            // Armed after the deadline's timer: at that instant the deadline's wait runs first.
            launch {
                delay(from + DEADLINE - currentTime)
                gate.complete(Unit)
            }
            advanceTimeBy(from + DEADLINE - currentTime)
            runCurrent()
            assertEquals(StopEnding.GIVEN_UP, loop.ending)
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
            assertEquals(0, harness.storage.openAppenders, "the shutdown ended at that instant too")

            advanceUntilIdle()
            assertEquals(StopEnding.GIVEN_UP, loop.ending, "the shutdown that ended next did nothing")
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a shutdown that fails after the deadline ended the runtime does nothing and its failure is reported`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val (harness, loop) =
                idle {
                    gate.await()
                    error("storage bug")
                }
            loop.stop(StopCause.USER)
            advanceTimeBy(DEADLINE)
            runCurrent()
            assertEquals(StopEnding.GIVEN_UP, loop.ending)
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(StopEnding.GIVEN_UP, loop.ending, "the shutdown that failed next did nothing")
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
            assertEquals(listOf("storage bug"), harness.uncaught.map { it.message }, "the failure is reported")
        }

    private companion object {
        const val DEADLINE = 100L
        val TIMEOUT = 10.seconds
    }
}
