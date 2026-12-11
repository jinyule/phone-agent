@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * The stop deadline counts from the moment the stop was claimed or the scope cancelled, not from
 * when the code that waits for it gets to run: the dispatch that wakes it up is held back here, and
 * the runtime still shows [Phase.Stopped] at the deadline, also while the run is stuck where it
 * cannot note the stop itself. Bounded: a wait left hanging fails the
 * test instead of the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopStopDeadlineStartTest {
    /**
     * An idle loop whose closing log hangs; [stopping] stops it while the first dispatch after it
     * lags by [LAG_MS]; [expected] must show exactly at the deadline counted from that moment.
     */
    private fun stoppedAtTheDeadline(
        expected: StopCause,
        stopping: (AgentLoop, Job) -> Unit,
    ) = runTest(timeout = TIMEOUT) {
        val harness = LoopHarness(this, config = LoopConfig(stopDeadlineMs = DEADLINE))
        val dispatcher = LaggingDispatcher(this, LAG_MS)
        val owner = SupervisorJob(backgroundScope.coroutineContext.job)
        val scope = CoroutineScope(owner + dispatcher)
        val loop = AgentLoop.start(harness.setup, LoopHarness.SESSION, harness.settings, scope)
        val close = CompletableDeferred<Unit>()
        harness.storage.beforeClose = { close.await() }
        try {
            runCurrent()
            val from = currentTime
            dispatcher.holdNext = true
            stopping(loop, owner)
            advanceTimeBy(from + DEADLINE - 1 - currentTime)
            runCurrent()
            assertFalse(loop.phase.value is Phase.Stopped, "1 ms before the deadline: ${loop.phase.value}")
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Phase.Stopped(expected), loop.phase.value, "at the deadline, though its wait ran late")
        } finally {
            close.complete(Unit)
            owner.cancel()
            withTimeout(JOIN_MS) { owner.join() }
        }
    }

    @Test
    fun `the deadline counts from the stop, not from when its wait runs`() =
        stoppedAtTheDeadline(StopCause.USER) { loop, _ -> loop.stop(StopCause.USER) }

    @Test
    fun `the deadline counts from the scope's cancellation, not from when its wait runs`() =
        stoppedAtTheDeadline(StopCause.SHUTDOWN) { _, owner -> owner.cancel() }

    /**
     * The run is inside a tool that ignores cancellation, so nothing but the stop's own wait can
     * note when the scope was cancelled: the deadline still counts from that moment.
     */
    @Test
    fun `with the run stuck in a tool, the deadline counts from the scope's cancellation`() =
        runTest(timeout = TIMEOUT) {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val tool =
                FakeTool("tap", RiskClass.WRITE, timeoutMs = TOOL_TIMEOUT_MS) { _, _ ->
                    entered.complete(Unit)
                    withContext(NonCancellable) { gate.await() }
                    ToolResult.ok("ok")
                }
            val model = FakeChatModel().calls(call("c1", "tap"))
            val harness =
                LoopHarness(this, model, tools = listOf(tool), config = LoopConfig(stopDeadlineMs = DEADLINE))
            val dispatcher = LaggingDispatcher(this, LAG_MS)
            val owner = SupervisorJob(backgroundScope.coroutineContext.job)
            val scope = CoroutineScope(owner + dispatcher)
            val loop = AgentLoop.start(harness.setup, LoopHarness.SESSION, harness.settings, scope)
            try {
                loop.followup(text("go"))
                entered.await()
                runCurrent()
                val from = currentTime
                dispatcher.holdNext = true
                owner.cancel()
                advanceTimeBy(from + DEADLINE - 1 - currentTime)
                runCurrent()
                assertFalse(loop.phase.value is Phase.Stopped, "1 ms before the deadline: ${loop.phase.value}")
                advanceTimeBy(1)
                runCurrent()
                assertEquals(
                    Phase.Stopped(StopCause.SHUTDOWN),
                    loop.phase.value,
                    "at the deadline, though its wait ran late",
                )
            } finally {
                gate.complete(Unit)
                owner.cancel()
                withTimeout(JOIN_MS) { owner.join() }
            }
        }

    private companion object {
        const val DEADLINE = 100L
        const val LAG_MS = 40L
        const val JOIN_MS = 2_000L
        const val TOOL_TIMEOUT_MS = 60_000L
        val TIMEOUT = 10.seconds
    }
}
