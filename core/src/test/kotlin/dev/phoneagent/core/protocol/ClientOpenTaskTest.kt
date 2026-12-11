@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Which of the computer's tool tasks is open ([ClientTasks.openTask]): the current one from the
 * moment it opens until it ends, whatever ends it, and none while the next one opens.
 */
class ClientOpenTaskTest {
    private val first = TaskId("pc-1")
    private val second = TaskId("pc-2")

    /** A WRITE tool `phone_tap`, each call held at the next of [gates]. */
    private fun taps(vararg gates: CompletableDeferred<Unit>): FakeTool {
        val left = ArrayDeque(gates.toList())
        return FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to INTEGER)) { call, _ ->
            left.removeFirstOrNull()?.await()
            ToolResult.ok("点了 ${call.args.getValue("n")}")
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

    /** What [ClientTasks.openTask] says each time the launcher is asked for a task. */
    private fun ClientRig.seenAtLaunch(): MutableList<TaskId?> {
        val seen = mutableListOf<TaskId?>()
        onLaunch = { seen += tasks.openTask }
        return seen
    }

    @Test
    fun `none is open before the first call, nor while its task opens, and the task is once it opened`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val seen = rig.seenAtLaunch()
            assertNull(rig.tasks.openTask)

            val running = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            assertEquals(listOf<TaskId?>(null), seen, "none while it opens")
            assertEquals(first, rig.tasks.openTask, "open while its call runs")
            gate.complete(Unit)
            running.await()
            assertEquals(first, rig.tasks.openTask, "and while it waits for the next call")
        }

    @Test
    fun `from a task's end until the next one opened, none is open`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            rig.tasks.submit(tap(1)).answer()
            val opening = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            rig.onLaunch = {
                opening.complete(Unit)
                held.await()
            }

            val ending = async { rig.tasks.end(first) }
            assertEquals(first, rig.tasks.openTask, "open until it ends")
            assertNotNull(ending.await())
            assertNull(rig.tasks.openTask, "ended")

            val next = async { rig.tasks.submit(tap(2)).answer() }
            opening.await()
            assertNull(rig.tasks.openTask, "held while the next one opens: the first ended, the next not open yet")
            held.complete(Unit)
            next.await()
            assertEquals(second, rig.tasks.openTask)
        }

    @Test
    fun `a task that idles out is no longer open`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            rig.tasks.submit(tap(1)).answer()
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS - 1)
            runCurrent()
            assertEquals(first, rig.tasks.openTask, "still waiting for the next call")

            advanceTimeBy(2)
            runCurrent()
            assertNull(rig.tasks.openTask)
        }

    @Test
    fun `a task the user stops while its call runs is no longer open`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()

            rig.tasks.pause()
            runCurrent()
            assertTrue(running.isCompleted)
            assertNull(rig.tasks.openTask)
        }

    @Test
    fun `a task stopped for a call given up stays open, until the user stops it`() =
        runTest {
            val rig = ClientRig(this, listOf(FakeTool("send", risk = RiskClass.OUTWARD)), policy = confirmSends())
            val waiting = rig.tasks.submit(call("send"))
            runCurrent()
            waiting.cancel()
            runCurrent()
            assertEquals(first, rig.tasks.openTask, "kept for the next call while its run is stopped")

            rig.tasks.pause()
            assertNull(rig.tasks.openTask, "ended at once: its run had stopped already")
        }

    @Test
    fun `a task stopped for a call given up stays open, until the computer ends it`() =
        runTest {
            val rig = ClientRig(this, listOf(FakeTool("send", risk = RiskClass.OUTWARD)), policy = confirmSends())
            val waiting = rig.tasks.submit(call("send"))
            runCurrent()
            waiting.cancel()
            runCurrent()
            assertEquals(first, rig.tasks.openTask)

            assertNotNull(rig.tasks.end(first))
            assertNull(rig.tasks.openTask)
        }

    @Test
    fun `the task is no longer open once the server closes and its run stopped`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()

            rig.tasks.close()
            runCurrent()
            assertTrue(running.isCompleted)
            assertNull(rig.tasks.openTask)
        }

    @Test
    fun `a call refused for the taken slot opens nothing`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            val seen = rig.seenAtLaunch()
            rig.slotTaken = true

            rig.tasks.submit(tap(1)).answer()
            assertEquals(listOf<TaskId?>(null), seen)
            assertNull(rig.tasks.openTask)
        }

    /** Asks once to confirm each `send`. */
    private fun confirmSends(): PolicyEngine {
        val asked = mutableSetOf<String>()
        return PolicyEngine { call, _, _ ->
            if (call.name == "send" && asked.add(call.id.value)) {
                Verdict.Confirm(ConfirmCard(call.id, ConfirmReason.OUTWARD, "send", target = "小王"))
            } else {
                Verdict.Allow
            }
        }
    }
}

private val INTEGER = buildJsonObject { put("type", "integer") }
