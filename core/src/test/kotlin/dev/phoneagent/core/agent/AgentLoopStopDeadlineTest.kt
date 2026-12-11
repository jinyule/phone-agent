@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.InboxEntry
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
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
 * A stop shows [Phase.Stopped] within `LoopConfig.stopDeadlineMs` of the first stop claimed (or of
 * the scope's cancellation), whatever hangs: a tool that ignores its cancellation, the intake's
 * record, a flush, the close, the reopening after a log failure. Then the log takes no more
 * writes and ends as a crash leaves it; `resume` repairs it so. A stop that ends in time is not
 * touched by the deadline. Bounded: a mutation that leaves a wait hanging fails the test instead
 * of the build, and each gate opens in a finally followed by a bounded join
 * ([LoopHarness.releasing]), so a failed assertion reports itself.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopStopDeadlineTest {
    private val deadline = LoopConfig.DEFAULT_STOP_DEADLINE_MS

    /** A tool that ignores its cancellation: it returns once [gate] opens, after [entered]. */
    private fun stubborn(
        entered: CompletableDeferred<Unit>,
        gate: CompletableDeferred<Unit>,
    ): FakeTool =
        FakeTool("tap", RiskClass.WRITE, timeoutMs = 3_600_000) { _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { gate.await() }
            ToolResult.ok("点了")
        }

    /** A loop whose tool `tap` (call c1) is running and ignores its cancellation until [gate] opens. */
    private suspend fun TestScope.stuckInTool(
        gate: CompletableDeferred<Unit>,
        config: LoopConfig = LoopConfig(),
    ): Pair<LoopHarness, AgentLoop> {
        val entered = CompletableDeferred<Unit>()
        val model = FakeChatModel().calls(call("c1", "tap"))
        val harness = LoopHarness(this, model, tools = listOf(stubborn(entered, gate)), config = config)
        val loop = harness.start()
        loop.followup(text("点一下"))
        entered.await()
        runCurrent()
        return harness to loop
    }

    /** An idle loop. */
    private suspend fun TestScope.idle(): Pair<LoopHarness, AgentLoop> {
        val harness = LoopHarness(this)
        val loop = harness.start()
        advanceUntilIdle()
        return harness to loop
    }

    /** Not [Phase.Stopped] 1 ms before [from] plus [deadline]; [expected] at that moment. */
    private fun TestScope.assertStoppedAtDeadline(
        loop: AgentLoop,
        from: Long,
        expected: StopCause,
        deadline: Long = this@AgentLoopStopDeadlineTest.deadline,
    ) {
        advanceTimeBy(from + deadline - 1 - currentTime)
        runCurrent()
        assertFalse(loop.phase.value is Phase.Stopped, "1 ms before the deadline: ${loop.phase.value}")
        advanceTimeBy(1)
        runCurrent()
        assertEquals(Phase.Stopped(expected), loop.phase.value, "at the deadline")
    }

    private fun LoopHarness.bytes(): ByteArray = storage.files.getValue(LOG).copyOf()

    @Test
    fun `a tool that ignores the stop leaves Stopped at the deadline and the log as a crash leaves it`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val (harness, loop) = stuckInTool(gate)
            harness.releasing(gate) {
                val stoppedAt = currentTime
                loop.stop(StopCause.USER)
                assertStoppedAtDeadline(loop, stoppedAt, StopCause.USER)
                assertTrue(harness.events().only<TaskStopped>().isEmpty(), "no task/stopped")
                val atDeadline = harness.bytes()

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
                assertEquals(atDeadline.decodeToString(), harness.bytes().decodeToString(), "nothing written after it")
                assertEquals(0, harness.storage.openAppenders, "the log was closed")
                assertEquals(emptyList<Throwable>(), harness.uncaught)

                val seq = harness.records().last().seq
                harness.resume()
                advanceUntilIdle()
                val repaired = harness.records().filter { it.seq > seq }.map { it.event }
                val result = (repaired[0] as ToolResultRecorded).result
                assertEquals(ToolStatus.OUTCOME_UNKNOWN, result.status, "the call started, so its outcome is unknown")
                assertEquals(StepEnded(1, 1, StepOutcome.FAILED), repaired[1])
                assertEquals(TurnEndReason.FAILED, (repaired[2] as TurnEnded).reason)
                assertEquals(listOf(SessionResumed(0)), repaired.drop(3), "repaired as a crash, then resumed")
                assertEquals(1, harness.events().only<ToolStarted>().size)
            }
        }

    @Test
    fun `a close that hangs ends the stop at the deadline, after task-stopped`() =
        runTest(timeout = TIMEOUT) {
            val (harness, loop) = idle()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeClose = { gate.await() }
            harness.releasing(gate) {
                val stoppedAt = currentTime
                loop.stop(StopCause.USER)
                assertStoppedAtDeadline(loop, stoppedAt, StopCause.USER)
                assertEquals(TaskStopped(StopCause.USER), harness.events().last())
                assertEquals(1, harness.storage.openAppenders, "the close still hangs")

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(0, harness.storage.openAppenders, "the close ended")
                assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
                assertEquals(emptyList<Throwable>(), harness.uncaught)
            }
        }

    @Test
    fun `a flush of task-stopped that hangs ends the stop at the deadline, and the close follows it`() =
        runTest(timeout = TIMEOUT) {
            val (harness, loop) = idle()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeSync = { gate.await() }
            harness.releasing(gate) {
                val stoppedAt = currentTime
                loop.stop(StopCause.USER)
                assertStoppedAtDeadline(loop, stoppedAt, StopCause.USER)
                assertEquals(TaskStopped(StopCause.USER), harness.events().last())
                assertEquals(0, harness.storage.syncCount, "the flush still hangs")

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(1, harness.storage.syncCount, "the flush under way ended")
                assertEquals(0, harness.storage.openAppenders, "then the log was closed")
                assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
                assertEquals(emptyList<Throwable>(), harness.uncaught)
            }
        }

    @Test
    fun `an input record that holds the log ends the stop at the deadline, and only that record is written`() =
        runTest(timeout = TIMEOUT) {
            val (harness, loop) = idle()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeAppend = {
                harness.storage.beforeAppend = {}
                gate.await()
            }
            harness.releasing(gate) {
                loop.followup(text("a"))
                runCurrent()
                val stoppedAt = currentTime
                loop.stop(StopCause.USER)
                assertStoppedAtDeadline(loop, stoppedAt, StopCause.USER)

                gate.complete(Unit)
                advanceUntilIdle()
                val added =
                    InboxSpliced(
                        InboxQueue.NEXT_TURN,
                        removed = 0,
                        added = listOf(InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text("a")))),
                    )
                assertEquals(listOf(LoopHarness.ATTENDED, added), harness.events(), "no clearing, no task/stopped")
                assertEquals(0, harness.storage.openAppenders)
                assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
                assertEquals(emptyList<Throwable>(), harness.uncaught)
            }
        }

    @Test
    fun `a scope cancelled while a tool ignores it shows Stopped SHUTDOWN at the deadline`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val (harness, loop) = stuckInTool(gate)
            harness.releasing(gate) {
                val cancelledAt = currentTime
                harness.loopScope.cancel()
                assertStoppedAtDeadline(loop, cancelledAt, StopCause.SHUTDOWN)
                val atDeadline = harness.bytes()

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(atDeadline.decodeToString(), harness.bytes().decodeToString(), "nothing written after it")
                assertEquals(Phase.Stopped(StopCause.SHUTDOWN), loop.phase.value)
                assertEquals(emptyList<Throwable>(), harness.uncaught)
                assertEquals(emptyList<Job>(), harness.running(), "the runtime's coroutines ended")
            }
        }

    @Test
    fun `a reopening that hangs after a log failure ends with Stopped ERROR at the deadline and writes nothing`() =
        runTest(timeout = TIMEOUT) {
            val harness = LoopHarness(this, FakeChatModel().answers("好了"))
            val loop = harness.start()
            advanceUntilIdle()
            val reopening = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            harness.storage.syncFailures = 1
            harness.storage.beforeRead = { path ->
                if (path == LOG) {
                    harness.storage.beforeRead = {}
                    reopening.complete(Unit)
                    gate.await()
                }
            }
            harness.releasing(gate) {
                loop.followup(text("go"))
                reopening.await()
                val failedAt = currentTime
                assertStoppedAtDeadline(loop, failedAt, StopCause.ERROR)
                val atDeadline = harness.bytes()

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(atDeadline.decodeToString(), harness.bytes().decodeToString(), "nothing written after it")
                assertEquals(0, harness.storage.openAppenders, "the store opened after the deadline was closed")
                assertEquals(Phase.Stopped(StopCause.ERROR), loop.phase.value)
                assertEquals(emptyList<Throwable>(), harness.uncaught)
                assertEquals(emptyList<Job>(), harness.running(), "the runtime's coroutines ended")
            }
        }

    @Test
    fun `a stop that ends in time is untouched by the deadline`() =
        runTest(timeout = TIMEOUT) {
            val model = FakeChatModel().hangs(delivered = "正在")
            val harness = LoopHarness(this, model)
            val loop = harness.start()
            loop.followup(text("go"))
            model.awaitStarted(1)
            runCurrent()
            loop.stop(StopCause.USER)
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
            assertEquals(
                emptyList<Job>(),
                harness.loopScope.coroutineContext.job.children
                    .toList(),
                "nothing of the runtime runs on once it stopped",
            )
            val stopped = harness.bytes()

            advanceTimeBy(deadline * 2)
            runCurrent()
            assertEquals(stopped.decodeToString(), harness.bytes().decodeToString())
            assertEquals(TaskStopped(StopCause.USER), harness.events().last())
            assertEquals(0, harness.storage.openAppenders)
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value)
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `the deadline is the one configured`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val (harness, loop) = stuckInTool(gate, LoopConfig(stopDeadlineMs = CONFIGURED))
            harness.releasing(gate) {
                val stoppedAt = currentTime
                loop.stop(StopCause.USER)
                assertStoppedAtDeadline(loop, stoppedAt, StopCause.USER, CONFIGURED)

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(emptyList<Throwable>(), harness.uncaught)
            }
        }

    @Test
    fun `a second stop does not move the deadline`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val (harness, loop) = stuckInTool(gate)
            harness.releasing(gate) {
                val stoppedAt = currentTime
                loop.stop(StopCause.USER)
                runCurrent()
                advanceTimeBy(deadline / 2)
                runCurrent()
                loop.stop(StopCause.ERROR)
                assertStoppedAtDeadline(loop, stoppedAt, StopCause.USER)

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(emptyList<Throwable>(), harness.uncaught)
            }
        }

    @Test
    fun `a run ended by an Error leaves none of its coroutines running`() =
        runTest(timeout = TIMEOUT) {
            val bug = NotImplementedError("tool bug")
            val tool = FakeTool("tap", RiskClass.WRITE) { _, _ -> throw bug }
            val harness = LoopHarness(this, FakeChatModel().calls(call("c1", "tap")), tools = listOf(tool))
            val loop = harness.start()
            loop.followup(text("点一下"))
            advanceUntilIdle()

            assertEquals(Phase.Stopped(StopCause.SHUTDOWN), loop.phase.value)
            assertEquals(TaskStopped(StopCause.SHUTDOWN), harness.events().last())
            // The class and message only: the coroutines may hand on a copy of the error.
            assertEquals(listOf(bug.toString()), harness.uncaught.map { it.toString() })
            assertEquals(
                emptyList<Job>(),
                harness.loopScope.coroutineContext.job.children
                    .toList(),
                "the deadline's watch ended with the shutdown",
            )
        }

    @Test
    fun `a scope cancelled before the loop first ran still shows Stopped SHUTDOWN at the deadline`() =
        runTest(timeout = TIMEOUT) {
            val harness = LoopHarness(this)
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeClose = { gate.await() }
            val loop = harness.start()
            harness.releasing(gate) {
                val cancelledAt = currentTime
                harness.loopScope.cancel()
                assertStoppedAtDeadline(loop, cancelledAt, StopCause.SHUTDOWN)
            }
            assertEquals(Phase.Stopped(StopCause.SHUTDOWN), loop.phase.value)
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    private companion object {
        const val LOG = "sessions/s1/session.jsonl"
        const val CONFIGURED = 2_000L
        val TIMEOUT = 10.seconds
    }
}
