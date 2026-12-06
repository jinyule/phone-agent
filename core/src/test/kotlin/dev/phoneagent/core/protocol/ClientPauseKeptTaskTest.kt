@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A task kept on the stop of a call given up, with a call queued behind it: its run's watcher
 * resumes it for that call, unless a pause is pending as the watcher settles the run (it may have
 * waited for the tasks' lock before the pause was asked for). Then the pause ends the task, or, if
 * it is cancelled before it has the lock, the queued call waits for the computer's next call. The
 * computer ending the task meanwhile answers the queued call not run.
 */
class ClientPauseKeptTaskTest {
    private val texts = ClientTexts()
    private val gate = CompletableDeferred<Unit>()
    private val hang =
        FakeTool("phone_hang", risk = RiskClass.WRITE) { _, _ ->
            gate.await()
            ToolResult.ok("好了")
        }
    private val tap = FakeTool("phone_tap", risk = RiskClass.WRITE) { _, _ -> ToolResult.ok("点了") }

    private class Kept(
        val rig: ClientRig,
        val run: TaskRuntime,
        val queued: ClientCall,
    )

    /**
     * The first call runs (and hangs), the second is queued behind it, and the first is given up:
     * its run is stopping, for the task to be kept. [beforeTheWatcher] runs before the watcher
     * settles the stopped run.
     */
    private suspend fun TestScope.keptWithACallQueued(beforeTheWatcher: suspend (ClientRig) -> Unit): Kept {
        val rig = ClientRig(this, listOf(hang, tap))
        val running = rig.tasks.submit(call("phone_hang", 1))
        runCurrent()
        val run = checkNotNull(rig.tasks.latest.value)
        val queued = assertInstanceOf(QueuedCall::class.java, rig.tasks.submit(call("phone_tap", 2)))
        running.cancel()
        beforeTheWatcher(rig)
        runCurrent()
        return Kept(rig, run, queued)
    }

    private suspend fun ClientRig.resumes(): Int = events().count { it is SessionResumed }

    private suspend fun TestScope.answeredNow(call: ClientCall): ClientAnswer {
        val answer = async { call.answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    private fun ClientAnswer.text(): String =
        assertInstanceOf(ClientAnswer.Result::class.java, this).result.content.joinToString("") {
            (it as ContentBlock.Text).text
        }

    @Test
    fun `the watcher resumes the kept task for the queued call with no pause asked for`() =
        runTest(timeout = TIMEOUT) {
            try {
                val kept = keptWithACallQueued {}

                assertEquals(1, kept.rig.resumes(), "resumed for the queued call")
                assertInstanceOf(ClientAnswer.Result::class.java, answeredNow(kept.queued))
                assertEquals(1, tap.calls.size)
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun `a pause pending as the watcher settles the stop resumes nothing and refuses the queued call`() =
        runTest(timeout = TIMEOUT) {
            try {
                // A pause asked for while the watcher waits for the lock ahead of it.
                val kept = keptWithACallQueued { it.tasks.pauses.ask() }
                val rig = kept.rig

                assertEquals(0, rig.resumes(), "not resumed once the pause was asked for")
                assertSame(kept.run, rig.tasks.latest.value, "no new run")
                rig.tasks.pause() // the pause, as it gets the lock
                rig.tasks.pauses.done()
                runCurrent()
                assertEquals(texts.paused, answeredNow(kept.queued).text())
                assertTrue(tap.calls.isEmpty(), "never ran")
                assertEquals(0, rig.resumes())
                assertEquals(null, rig.tasks.openTask, "the pause ended the task")
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun `a pause asked for before the watcher settles the stop ends the kept task`() =
        runTest(timeout = TIMEOUT) {
            try {
                val kept = keptWithACallQueued { it.tasks.pause() }
                val rig = kept.rig

                assertEquals(texts.paused, answeredNow(kept.queued).text())
                assertTrue(tap.calls.isEmpty())
                assertEquals(0, rig.resumes())
                assertEquals(null, rig.tasks.openTask)
                assertTrue(rig.tasks.paused.value)
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun `a pause cancelled after the watcher held off leaves the queued call for the next call`() =
        runTest(timeout = TIMEOUT) {
            try {
                val kept = keptWithACallQueued { it.tasks.pauses.ask() }
                val rig = kept.rig
                rig.tasks.pauses.done() // cancelled before it had the lock
                runCurrent()
                val waiting = async { kept.queued.answer() }
                runCurrent()
                assertFalse(waiting.isCompleted, "still queued in the kept task")
                assertEquals(0, rig.resumes())

                val next = rig.tasks.submit(call("phone_tap", 3))
                runCurrent()
                assertEquals(1, rig.resumes(), "the next call resumes the task")
                assertInstanceOf(ClientAnswer.Result::class.java, waiting.await())
                assertInstanceOf(ClientAnswer.Result::class.java, answeredNow(next))
                assertEquals(2, tap.calls.size, "both ran, in order")
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun `the computer ending the kept task ahead of a pending pause answers its queued call not run`() =
        runTest(timeout = TIMEOUT) {
            try {
                // The pause waits for the lock behind the watcher and the computer's end.
                val kept = keptWithACallQueued { it.tasks.pauses.ask() }
                val rig = kept.rig
                val id = checkNotNull(rig.tasks.openTask)
                assertEquals(0, rig.resumes(), "not resumed once the pause was asked for")
                var workingAtReturn: Boolean? = null
                val ended = async { rig.tasks.end(id).also { workingAtReturn = rig.tasks.working.value } }
                runCurrent()

                assertTrue(ended.isCompleted, "returned once the task ended")
                assertEquals(false, workingAtReturn, "no work left as it returned")
                assertEquals(texts.notRun, answeredNow(kept.queued).text())
                rig.tasks.pause() // the pause, as it gets the lock
                rig.tasks.pauses.done()
                runCurrent()
                assertTrue(rig.tasks.paused.value)
                assertFalse(rig.tasks.working.value)
                assertNull(rig.tasks.openTask)
                assertTrue(tap.calls.isEmpty(), "never ran")
                assertEquals(0, rig.resumes())
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun `the computer ending the kept task after a pause was cancelled answers its queued call not run`() =
        runTest(timeout = TIMEOUT) {
            try {
                val kept = keptWithACallQueued { it.tasks.pauses.ask() }
                val rig = kept.rig
                rig.tasks.pauses.done() // cancelled before it had the lock
                runCurrent()
                val waiting = async { kept.queued.answer() }
                runCurrent()
                assertFalse(waiting.isCompleted, "still queued in the kept task")

                rig.tasks.end(checkNotNull(rig.tasks.openTask))
                runCurrent()
                assertTrue(waiting.isCompleted, "answered as the task ended")
                assertEquals(texts.notRun, waiting.await().text())
                assertFalse(rig.tasks.working.value)
                assertInstanceOf(ClientAnswer.Result::class.java, answeredNow(rig.tasks.submit(call("phone_tap", 3))))
                assertEquals(2, rig.launches.size, "the next call opened a new task")
                assertEquals(1, tap.calls.size, "only the next call ran")
                assertEquals(0, rig.resumes())
            } finally {
                gate.complete(Unit)
            }
        }
}

private val TIMEOUT = 10.seconds
