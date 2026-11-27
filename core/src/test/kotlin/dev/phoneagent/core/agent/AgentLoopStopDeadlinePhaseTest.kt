@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ports.Question
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Once a stop ran out of time and shows [Phase.Stopped], the driver let go later never shows
 * another phase: not the phase a turn settles in, not [Phase.Running] for the next step, not
 * [Phase.Waiting] for a prompt. Each case holds the record written right before that phase until
 * the deadline passed, then lets it go, and sees every phase shown from then on (an unconfined
 * collector sees each value set). Bounded: a mutation that leaves a wait hanging fails the test.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopStopDeadlinePhaseTest {
    /**
     * Runs [model] with [tools] until the append of a [type] record, stops there and lets the
     * deadline pass, then lets the append go on; returns the phases shown from the deadline on.
     */
    private fun phasesAfterDeadline(
        model: FakeChatModel,
        tools: List<Tool>,
        type: String,
    ): List<Phase> {
        val shown = mutableListOf<Phase>()
        runTest(timeout = TIMEOUT) {
            val harness = LoopHarness(this, model, tools = tools)
            val loop = harness.start()
            val held = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeAppendOf = { bytes ->
                if ("\"type\":\"$type\"" in bytes.decodeToString()) {
                    harness.storage.beforeAppendOf = {}
                    held.complete(Unit)
                    gate.await()
                }
            }
            loop.followup(text("开始"))
            held.await()
            runCurrent()
            loop.stop(StopCause.USER)
            advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value, "the deadline passed")
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { loop.phase.collect { shown += it } }

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }
        return shown
    }

    @Test
    fun `a turn's end let go after the deadline does not show the phase the turn settles in`() {
        val shown = phasesAfterDeadline(FakeChatModel().answers("好了"), emptyList(), "turn/end")
        assertEquals(listOf(Phase.Stopped(StopCause.USER)), shown)
    }

    @Test
    fun `a step's end let go after the deadline does not show the next step running`() {
        val model = FakeChatModel().calls(call("c1", "tap"))
        val shown = phasesAfterDeadline(model, listOf(FakeTool("tap", RiskClass.WRITE)), "step/end")
        assertEquals(listOf(Phase.Stopped(StopCause.USER)), shown)
    }

    @Test
    fun `a question let go after the deadline does not show the task waiting`() {
        val ask =
            FakeTool("ask", RiskClass.WRITE, timeoutMs = 3_600_000) { _, ctx ->
                ctx.interaction.ask(Question("哪个账号？"))
                ToolResult.ok("问了")
            }
        val shown = phasesAfterDeadline(FakeChatModel().calls(call("c1", "ask")), listOf(ask), "question/asked")
        assertEquals(listOf(Phase.Stopped(StopCause.USER)), shown)
    }

    @Test
    fun `a question that ignores the stop does not show the phase before it when it expires after the deadline`() =
        runTest(timeout = TIMEOUT) {
            // The tool asks inside NonCancellable: the stop cannot cut the wait, so the prompt
            // expires on its own after the deadline and restores the phase it found (Running).
            val ask =
                FakeTool("ask", RiskClass.WRITE, timeoutMs = 3_600_000) { _, ctx ->
                    withContext(NonCancellable) { ctx.interaction.ask(Question("哪个账号？")) }
                    ToolResult.ok("问了")
                }
            val config = LoopConfig(questionTimeoutMs = QUESTION_MS, stopDeadlineMs = DEADLINE_MS)
            val model = FakeChatModel().calls(call("c1", "ask"))
            val harness = LoopHarness(this, model, tools = listOf(ask), config = config)
            val loop = harness.start()
            val shown = mutableListOf<Phase>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { loop.phase.collect { shown += it } }
            loop.followup(text("开始"))
            runCurrent()
            assertTrue(loop.phase.value is Phase.Waiting, "asked: ${loop.phase.value}")
            loop.stop(StopCause.USER)
            advanceTimeBy(DEADLINE_MS)
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.USER), loop.phase.value, "the deadline passed")

            advanceTimeBy(QUESTION_MS)
            runCurrent()
            withTimeout(LoopHarness.JOIN_MS) { harness.running().forEach { it.join() } }
            assertEquals(listOf(Phase.Stopped(StopCause.USER)), shown.dropWhile { it !is Phase.Stopped })
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    private companion object {
        val TIMEOUT = 10.seconds
        const val QUESTION_MS = 250L
        const val DEADLINE_MS = 100L
    }
}
