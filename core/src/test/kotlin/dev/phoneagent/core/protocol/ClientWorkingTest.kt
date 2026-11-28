@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Whether the computer's task has work ([ClientTasks.working]): a call submitted and not answered
 * yet. Waiting for the computer's next call is not work, so the phone sleeps then.
 */
class ClientWorkingTest {
    /** A WRITE tool `phone_tap`, each call held at the next of [gates]. */
    private fun taps(vararg gates: CompletableDeferred<Unit>): FakeTool {
        val left = ArrayDeque(gates.toList())
        return FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to INTEGER)) { _, _ ->
            left.removeFirstOrNull()?.await()
            ToolResult.ok("点了")
        }
    }

    private fun tap(n: Int) =
        call(
            "phone_tap",
            n.toLong(),
            buildJsonObject {
                put("n", n)
                put("reason", "点第 $n 个")
            },
        )

    @Test
    fun `a call is work from its submission to its answer, the wait for the next one is not`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            assertFalse(rig.tasks.working.value, "no task")
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            assertTrue(rig.tasks.working.value, "running")
            gate.complete(Unit)
            runCurrent()
            assertTrue(first.isCompleted)
            assertFalse(rig.tasks.working.value, "answered: the task waits for the computer")
            val phase =
                rig.tasks.latest.value!!
                    .phase.value
            assertFalse(phase is Phase.Stopped, "and goes on: $phase")

            val second = rig.tasks.submit(tap(2))
            assertTrue(rig.tasks.working.value, "submitted, before it runs")
            val answer = async { second.answer() }
            runCurrent()
            assertTrue(answer.isCompleted)
            assertFalse(rig.tasks.working.value)

            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()
            assertEquals(1, rig.launches.size)
            assertFalse(rig.tasks.working.value, "ended idle")
        }

    @Test
    fun `a call queued behind the running one is work until it is answered too`() =
        runTest {
            val gates = List(2) { CompletableDeferred<Unit>() }
            val rig = ClientRig(this, listOf(taps(*gates.toTypedArray())))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            val second = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()
            gates[0].complete(Unit)
            runCurrent()
            assertTrue(first.isCompleted)
            assertTrue(rig.tasks.working.value, "the queued one runs now")
            gates[1].complete(Unit)
            runCurrent()
            assertTrue(second.isCompleted)
            assertFalse(rig.tasks.working.value)
        }

    @Test
    fun `calls given up are no work once out of the queue or stopped`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = rig.tasks.submit(tap(1))
            val queued = rig.tasks.submit(tap(2))
            runCurrent()
            queued.cancel()
            assertTrue(rig.tasks.working.value, "the running one still is")
            running.cancel()
            runCurrent()
            assertFalse(rig.tasks.working.value, "its run stopped, the task waits for the computer")
        }

    @Test
    fun `a call given up before it runs is no work from then on`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            assertTrue(first.isCompleted, "the task is open and waits for the computer")
            val second = rig.tasks.submit(tap(2))
            assertTrue(rig.tasks.working.value, "submitted, before it runs")
            second.cancel()
            assertFalse(rig.tasks.working.value, "out of the queue, and nothing runs")
            runCurrent()
            assertFalse(rig.tasks.working.value, "the task waits for the computer again")
            val third = async { rig.tasks.submit(tap(3)).answer() }
            runCurrent()
            assertTrue(third.isCompleted, "and takes the next call")
            assertEquals(1, rig.launches.size)
        }

    @Test
    fun `pausing and closing end the work`() =
        runTest {
            for (end in listOf<suspend (ClientTasks) -> Unit>({ it.pause() }, { it.close() })) {
                val rig = ClientRig(this, listOf(taps(CompletableDeferred())))
                val running = async { rig.tasks.submit(tap(1)).answer() }
                val queued = async { rig.tasks.submit(tap(2)).answer() }
                runCurrent()
                assertTrue(rig.tasks.working.value)
                end(rig.tasks)
                runCurrent()
                assertTrue(running.isCompleted && queued.isCompleted)
                assertFalse(rig.tasks.working.value)
            }
        }

    @Test
    fun `a refused call is no work`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            rig.slotTaken = true
            assertTrue(rig.tasks.submit(tap(1)) !is QueuedCall)
            assertFalse(rig.tasks.working.value, "the slot was taken")
            rig.slotTaken = false
            rig.tasks.pause()
            rig.tasks.submit(tap(2))
            assertFalse(rig.tasks.working.value, "paused")
        }

    private companion object {
        val INTEGER = buildJsonObject { put("type", "integer") }
    }
}
