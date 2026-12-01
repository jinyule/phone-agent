package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The computer's tasks as their server closes: the calls queued are answered at once, nothing queued
 * runs, and [ClientTasks.awaitClosed] returns once the task has ended. The orders of closing and of
 * the connections giving their calls up are those of the review probes of the close (moved here).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClientClosingTest {
    private val texts = ClientTexts()

    /** Waits for the user on the phone: the policy asks to confirm it. */
    private val write = FakeTool("test_write", risk = RiskClass.OUTWARD)
    private val read = FakeTool("test_read")

    /** Holds its run, whatever stops it, until [release]. */
    private val release = CompletableDeferred<Unit>()
    private val hold =
        FakeTool("test_hold") { _, _ ->
            withContext(NonCancellable) { release.await() }
            ToolResult.ok("test-held")
        }

    private fun TestScope.rig() =
        ClientRig(
            this,
            listOf(write, read, hold),
            policy =
                PolicyEngine { call, intent, _ ->
                    if (intent.kind == IntentKind.OUTWARD) {
                        Verdict.Confirm(
                            ConfirmCard(call.id, ConfirmReason.OUTWARD, "test-confirm", target = "test-target"),
                        )
                    } else {
                        Verdict.Allow
                    }
                },
        )

    private suspend fun ClientRig.stops(): List<StopCause> = events().filterIsInstance<TaskStopped>().map { it.cause }

    private suspend fun ClientRig.resumed(): Boolean = events().any { it is SessionResumed }

    /** [call]'s answer, which must be there already, without virtual time passing. */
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

    /** A call to `test_write`, waiting for the user on the phone. */
    private suspend fun TestScope.waiting(rig: ClientRig): ClientCall {
        val running = rig.tasks.submit(call("test_write"))
        runCurrent()
        assertEquals(WaitReason.USER, running.waitingFor)
        return running
    }

    @Test
    fun `closing answers the queued calls at once, and is awaited until the run has stopped`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            rig.tasks.submit(call("test_hold"))
            runCurrent()
            val queued = rig.tasks.submit(call("test_read", 2))
            rig.tasks.close()
            assertEquals(texts.notRun, answeredNow(queued).text(), "answered before the run stops")
            val closed =
                async {
                    rig.tasks.awaitClosed()
                    rig.tasks.working.value
                }
            runCurrent()
            assertFalse(closed.isCompleted, "awaited while the run holds")
            assertTrue(rig.tasks.working.value, "the held call still runs")

            release.complete(Unit)
            runCurrent()
            assertTrue(closed.isCompleted)
            assertFalse(closed.await(), "working once awaited")
            assertEquals(listOf(StopCause.SHUTDOWN), rig.stops())
            assertTrue(read.calls.isEmpty(), "the queued call never ran")
        }

    @Test
    fun `closing, then the running call given up, stops the task as a shutdown`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val running = waiting(rig)
            rig.tasks.close()
            running.cancel()
            runCurrent()
            assertEquals(ClientAnswer.GivenUp, running.answer())
            assertEquals(listOf(StopCause.SHUTDOWN), rig.stops())
            assertFalse(rig.tasks.paused.value)
        }

    @Test
    fun `closing, then the running call given up and the queued one later, runs nothing queued`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val running = waiting(rig)
            val queued = rig.tasks.submit(call("test_read", 2))
            rig.tasks.close()
            running.cancel()
            runCurrent()
            assertEquals(listOf(StopCause.SHUTDOWN), rig.stops())
            assertFalse(rig.resumed(), "the closed task is not resumed")
            assertTrue(read.calls.isEmpty(), "the queued call never ran")
            queued.cancel()
            assertEquals(texts.notRun, answeredNow(queued).text(), "answered as it was closed, not given up")
        }

    @Test
    fun `a call given up just before the server closes stops as the user's, and nothing queued runs`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val running = waiting(rig)
            val queued = rig.tasks.submit(call("test_read", 2))
            running.cancel()
            rig.tasks.close()
            val closed = async { rig.tasks.awaitClosed() }
            runCurrent()
            assertTrue(closed.isCompleted, "over once its run stopped, not kept for the next call")
            assertEquals(listOf(StopCause.USER), rig.stops(), "the first stop counts")
            assertFalse(rig.resumed(), "the closed task is not resumed")
            assertTrue(read.calls.isEmpty(), "the queued call never ran")
            assertFalse(rig.tasks.paused.value, "a stop for a call given up is no pause")
            assertEquals(texts.notRun, answeredNow(queued).text())
            assertEquals(1, rig.launches.size)
        }

    @Test
    fun `a task stopped for a call given up is closed at once`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            waiting(rig).cancel()
            runCurrent()
            assertEquals(listOf(StopCause.USER), rig.stops())
            rig.tasks.close()
            val closed = async { rig.tasks.awaitClosed() }
            runCurrent()
            assertTrue(closed.isCompleted, "nothing left to wait for")
            assertEquals(texts.notRun, answeredNow(rig.tasks.submit(call("test_read", 2))).text())
            assertFalse(rig.resumed())
            assertEquals(1, rig.launches.size)
        }

    @Test
    fun `closing after the task idled stops its run, and is awaited until it has`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            answeredNow(rig.tasks.submit(call("test_read")))
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()
            val run = checkNotNull(rig.tasks.latest.value)
            assertFalse(run.phase.value is Phase.Stopped, "an idle task's run is not stopped")
            rig.tasks.close()
            val closed =
                async {
                    rig.tasks.awaitClosed()
                    run.phase.value
                }
            runCurrent()
            assertTrue(closed.isCompleted)
            assertEquals(Phase.Stopped(StopCause.SHUTDOWN), closed.await())
        }

    @Test
    fun `with no task opened, closing is over at once`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            rig.tasks.close()
            val closed = async { rig.tasks.awaitClosed() }
            runCurrent()
            assertTrue(closed.isCompleted)
        }
}
