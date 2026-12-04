@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.text
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
 * The run a client's next call resumes after a call given up, when that call's stop was given up
 * at its deadline: input queued on the stopped run before the stop does not reach the resumed one.
 * While a write of the stopped run is still under way the task cannot go on: it ends, the call is
 * answered as not run, and the next call opens a new task. Bounded: every gate opens in a finally.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ClientTasksReviveTest {
    @Test
    fun `a steer queued before the stop of a call given up past its deadline does not reach the resumed run`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val hang =
                FakeTool("phone_hang", risk = RiskClass.WRITE) { _, _ ->
                    withContext(NonCancellable) { gate.await() }
                    ToolResult.ok("好了")
                }
            val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }
            val rig = ClientRig(this, listOf(hang, tap))
            try {
                val handle = rig.tasks.submit(call("phone_hang"))
                runCurrent()
                val run = rig.tasks.latest.value!!
                run.steer(text(STEERED))
                runCurrent()
                handle.cancel()
                advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
                runCurrent()
                assertEquals(Phase.Stopped(StopCause.USER), run.phase.value)
                val stopped = rig.events()
                assertTrue(stopped.none { it is TaskStopped }, "the stop was given up at its deadline")

                val next = async { rig.tasks.submit(call("phone_tap", id = 2)).answer() }
                runCurrent()
                assertTrue(next.isCompleted, "the next call ran in the resumed run")
                val after = rig.events().drop(stopped.size)
                val resumedAt = after.indexOfFirst { it is SessionResumed }
                val inputAt = after.indexOfFirst { it is InboxSpliced && it.added.isNotEmpty() }
                assertEquals(
                    listOf(InboxSpliced(InboxQueue.NEXT_STEP, removed = 1)),
                    after.subList(resumedAt, inputAt).filterIsInstance<InboxSpliced>(),
                    "the steer is cleared after the resume, before the run's own input",
                )
                val said = after.filterIsInstance<UserMessage>().flatMap { it.parts }.toString()
                assertTrue(STEERED !in said, "the steer reached no turn: $said")
            } finally {
                gate.complete(Unit)
                runCurrent()
            }
            assertEquals(emptyList<Throwable>(), rig.uncaught)
        }

    @Test
    fun `a call while the given-up run still writes the log ends the task, and the next call opens a new one`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }
            val rig = ClientRig(this, listOf(tap))
            rig.storage.beforeAppendOf = { bytes ->
                if ("\"type\":\"tool/started\"" in bytes.decodeToString()) {
                    rig.storage.beforeAppendOf = {}
                    held.complete(Unit)
                    gate.await()
                }
            }
            try {
                val handle = rig.tasks.submit(call("phone_tap"))
                held.await()
                runCurrent()
                val run = rig.tasks.latest.value!!
                handle.cancel()
                advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
                runCurrent()
                assertEquals(Phase.Stopped(StopCause.USER), run.phase.value)

                val refused = async { rig.tasks.submit(call("phone_tap", id = 2)).answer() }
                runCurrent()
                assertEquals(rig.texts.notRun, refused.await().text())
                assertEquals(1, rig.launches.size, "no task opened meanwhile")
                assertEquals(0, tap.calls.size)
                assertFalse(rig.tasks.working.value, "the ended task is no work")

                gate.complete(Unit)
                runCurrent()
                val next = async { rig.tasks.submit(call("phone_tap", id = 3)).answer() }
                runCurrent()
                assertTrue(next.isCompleted, "the next call ran")
                assertEquals(2, rig.launches.size, "in a new task")
                assertTrue("点了" in next.await().text())
            } finally {
                gate.complete(Unit)
                runCurrent()
            }
            assertEquals(emptyList<Throwable>(), rig.uncaught)
        }

    private fun ClientAnswer.text(): String =
        (this as ClientAnswer.Result).result.content.joinToString("") { (it as ContentBlock.Text).text }

    private companion object {
        const val STEERED = "手机上排队的插话"
        val TIMEOUT = 10.seconds
    }
}
