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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * The run a client's next call resumes after a call given up, when that call's stop was given up
 * at its deadline: input queued on the stopped run before the stop does not reach the resumed one.
 * While a write of the stopped run is still under way the task cannot go on: it ends, the call is
 * answered as not run, and the next call opens a new task. A resume that fails otherwise ends the
 * task the same way, its failure going on to whoever resumed it, as does a resume that is
 * cancelled or throws an error. Bounded: every gate opens in a finally.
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

    @Test
    fun `a resume that fails ends the task, its call not run, and the server still closes`() =
        runTest(timeout = TIMEOUT) {
            val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }
            val rig = ClientRig(this, listOf(waiting(), tap))
            val task = givenUp(rig)
            rig.storage.beforeRead = unreadableLogs

            val thrown = submitFailure(rig, call("phone_tap", id = 2))
            assertEquals(UNREADABLE, thrown?.message, "the call that resumed it gets the failure")

            rig.storage.beforeRead = {}
            val closed =
                async {
                    rig.tasks.close()
                    rig.tasks.awaitClosed()
                }
            runCurrent()
            assertTrue(closed.isCompleted, "closing does not wait for a task that ended")
            assertTrue(task.stopped, "nothing resumed its stopped run")
            assertNull(rig.tasks.openTask, "the task ended")
            assertEquals(0, tap.calls.size, "the call whose resume failed never ran")
            assertFalse(rig.tasks.working.value)
            assertEquals(emptyList<Throwable>(), rig.uncaught)
        }

    @Test
    fun `after a resume that failed the next call opens a new task and runs only itself`() =
        runTest(timeout = TIMEOUT) {
            val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }
            val rig = ClientRig(this, listOf(waiting(), tap))
            givenUp(rig)
            rig.storage.beforeRead = unreadableLogs
            assertEquals(UNREADABLE, submitFailure(rig, call("phone_tap", id = 2))?.message)
            rig.storage.beforeRead = {}

            val next = async { rig.tasks.submit(call("phone_tap", id = 3)).answer() }
            runCurrent()
            assertTrue(next.isCompleted, "the next call ran")
            assertTrue("点了" in next.await().text())
            assertEquals(2, rig.launches.size, "in a new task")
            assertEquals(1, tap.calls.size, "the call whose resume failed did not run in it")
            assertEquals(emptyList<Throwable>(), rig.uncaught)
        }

    @Test
    fun `a call queued as the given-up run stops is answered not run when its resume fails`() =
        runTest(timeout = TIMEOUT) {
            val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }
            val rig = ClientRig(this, listOf(waiting(), tap))
            val handle = rig.tasks.submit(call("phone_wait"))
            runCurrent()
            val task = (handle as QueuedCall).task
            handle.cancel()
            val queued = async { rig.tasks.submit(call("phone_tap", id = 2)).answer() }
            rig.storage.beforeRead = unreadableLogs
            runCurrent()

            assertTrue(queued.isCompleted, "the queued call is answered")
            assertEquals(rig.texts.notRun, queued.await().text())
            assertTrue(task.stopped, "nothing resumed its stopped run")
            assertNull(rig.tasks.openTask, "the task ended")
            assertEquals(0, tap.calls.size)
            assertEquals(listOf(UNREADABLE), rig.uncaught.map { it.message }, "the watcher's failure goes on")
            rig.storage.beforeRead = {}
            val closed =
                async {
                    rig.tasks.close()
                    rig.tasks.awaitClosed()
                }
            runCurrent()
            assertTrue(closed.isCompleted, "closing does not wait for a task that ended")
        }

    @Test
    fun `a resume cancelled ends the task, and the cancellation goes on as it was`() =
        runTest(timeout = TIMEOUT) {
            val cancelled = CancellationException("the resume was cancelled")
            assertEndedBy(cancelled) { rig ->
                val submitting = async { rig.tasks.submit(call("phone_tap", id = 2)) }
                runCurrent()
                assertTrue(submitting.isCompleted, "the resume is over")
                submitting.getCompletionExceptionOrNull()
            }
        }

    @Test
    fun `a resume that throws an error ends the task, and the error goes on as it was`() =
        runTest(timeout = TIMEOUT) {
            val error = ResumeError()
            assertEndedBy(error) { rig ->
                try {
                    rig.tasks.submit(call("phone_tap", id = 2))
                    null
                } catch (expected: ResumeError) {
                    expected
                }
            }
        }

    /**
     * A call to a task kept after a call given up resumes it, the read of its log throwing
     * [thrown]; [submit] submits it and returns what came of it. That is [thrown] itself, and the
     * task has ended: its queued call answered, so no work is left, and nothing of it runs. The next
     * call opens a new task that runs only itself, and the server closes at once.
     */
    private suspend fun TestScope.assertEndedBy(
        thrown: Throwable,
        submit: suspend TestScope.(ClientRig) -> Throwable?,
    ) {
        val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }
        val rig = ClientRig(this, listOf(waiting(), tap))
        val task = givenUp(rig)
        rig.storage.beforeRead = { path -> if (path.startsWith("sessions/")) throw thrown }
        assertSame(thrown, submit(rig), "what the resume threw goes on as it was")
        rig.storage.beforeRead = {}
        runCurrent()
        assertNull(rig.tasks.openTask, "the task ended")
        assertTrue(task.stopped, "nothing resumed its stopped run")
        assertFalse(rig.tasks.working.value, "its queued call was answered")
        assertEquals(0, tap.calls.size, "the call whose resume failed never ran")

        val next = async { rig.tasks.submit(call("phone_tap", id = 3)).answer() }
        runCurrent()
        assertTrue(next.isCompleted, "the next call ran")
        assertEquals(2, rig.launches.size, "in a new task")
        assertEquals(1, tap.calls.size, "the call whose resume failed did not run in it")
        val closed =
            async {
                rig.tasks.close()
                rig.tasks.awaitClosed()
            }
        runCurrent()
        assertTrue(closed.isCompleted, "closing does not wait")
        assertEquals(emptyList<Throwable>(), rig.uncaught)
    }

    /** Fails every read of a session log, as a disk that cannot be read now; the audit stays readable. */
    private val unreadableLogs: suspend (String) -> Unit = { path ->
        if (path.startsWith("sessions/")) throw IOException(UNREADABLE)
    }

    /** A tool that waits until it is cancelled: a call given up stops its run at once. */
    private fun waiting() = FakeTool("phone_wait", risk = RiskClass.WRITE) { _, _ -> awaitCancellation() }

    /** Runs a call of [rig] and gives it up: the task is kept, its run stopped, for the next call. */
    private suspend fun TestScope.givenUp(rig: ClientRig): ClientTask {
        val handle = rig.tasks.submit(call("phone_wait"))
        runCurrent()
        val run = rig.tasks.latest.value!!
        handle.cancel()
        runCurrent()
        assertEquals(Phase.Stopped(StopCause.USER), run.phase.value)
        val task = (handle as QueuedCall).task
        assertTrue(task.stopped, "kept for the next call")
        assertEquals(task.taskId, rig.tasks.openTask)
        return task
    }

    /** What submitting [call] to [rig] threw, `null` when it did not. */
    private suspend fun submitFailure(
        rig: ClientRig,
        call: McpOutcome.Call,
    ): IOException? =
        try {
            rig.tasks.submit(call)
            null
        } catch (expected: IOException) {
            expected
        }

    private fun ClientAnswer.text(): String =
        (this as ClientAnswer.Result).result.content.joinToString("") { (it as ContentBlock.Text).text }

    private companion object {
        const val STEERED = "手机上排队的插话"
        const val UNREADABLE = "the log cannot be read now"
        val TIMEOUT = 10.seconds
    }
}

/** An error a resume throws: not an exception, so no handler for exceptions catches it. */
private class ResumeError : Error("the resume failed with an error")
