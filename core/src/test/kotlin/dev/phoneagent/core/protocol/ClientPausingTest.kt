package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The user on the phone pausing the computer, and allowing it again before the paused run has
 * stopped: the paused task is over, whatever was queued in it never runs, and allowing is not taken
 * back. The orders are those of the review probes of the pause (moved here).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClientPausingTest {
    private val texts = ClientTexts()

    /** Waits for the user on the phone: the policy asks to confirm it. */
    private val write = FakeTool("test_write", risk = RiskClass.OUTWARD)
    private val read = FakeTool("test_read")

    private fun TestScope.rig() =
        ClientRig(
            this,
            listOf(write, read),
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
    fun `a call that comes once allowed again, before the paused run stopped, does not resume it`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            waiting(rig).cancel()
            rig.tasks.pause()
            rig.tasks.allow()
            val next = rig.tasks.submit(call("test_read", 2))
            runCurrent()
            assertFalse(rig.resumed(), "the paused task is over")
            assertTrue(read.calls.isEmpty(), "nothing runs in the paused task")
            assertEquals(texts.notRun, answeredNow(next).text())
            assertFalse(rig.tasks.paused.value, "allowed again")
        }

    @Test
    fun `a call that comes once allowed again, before the paused run stopped, is answered without waiting for it`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            waiting(rig)
            rig.tasks.pause()
            rig.tasks.allow()
            val next = rig.tasks.submit(call("test_read", 2))
            val answer = async(start = CoroutineStart.UNDISPATCHED) { next.answer() }
            assertTrue(answer.isCompleted, "answered while the paused run still stops")
            assertEquals(texts.notRun, answer.await().text())
            runCurrent()
            assertTrue(read.calls.isEmpty())
        }

    @Test
    fun `a call queued before the pause never runs, though allowed again before the run stopped`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val running = waiting(rig)
            val queued = rig.tasks.submit(call("test_read", 2))
            running.cancel()
            rig.tasks.pause()
            rig.tasks.allow()
            runCurrent()
            assertFalse(rig.resumed(), "the paused task is over")
            assertTrue(read.calls.isEmpty())
            assertEquals(texts.paused, answeredNow(queued).text(), "answered as the phone paused")
        }

    @Test
    fun `allowing again before the paused run stopped is not taken back as it stops`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            waiting(rig)
            val queued = rig.tasks.submit(call("test_read", 2))
            rig.tasks.pause()
            rig.tasks.allow()
            runCurrent()
            assertFalse(rig.tasks.paused.value, "still allowed once the run stopped")
            assertFalse(rig.resumed())
            assertTrue(read.calls.isEmpty())
            assertEquals(texts.paused, answeredNow(queued).text())
        }

    @Test
    fun `allowed again once the paused run stopped, the next call opens a new task`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            waiting(rig).cancel()
            rig.tasks.pause()
            runCurrent()
            rig.tasks.allow()
            answeredNow(rig.tasks.submit(call("test_read", 2)))
            assertFalse(rig.resumed())
            assertEquals(2, rig.launches.size)
            assertEquals(1, read.calls.size)
        }
}
