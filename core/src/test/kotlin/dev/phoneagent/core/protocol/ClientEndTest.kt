@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The computer ending its own tool task ([ClientTasks.end], what `task_cancel` naming it does):
 * stopped as by the user, but ended for good and without pausing the server.
 */
class ClientEndTest {
    private val texts = ClientTexts()
    private val first = TaskId("pc-1")

    /** A WRITE tool `phone_tap`, each call held at the next of [gates]; answers "点了 <n>". */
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

    private fun ClientAnswer.text(): String =
        (this as ClientAnswer.Result).result.content.joinToString("") { (it as ContentBlock.Text).text }

    @Test
    fun `ending the task stops its run as the user's stop would, ends it, and pauses nothing`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()

            val run = rig.tasks.latest.value
            val ended = async { rig.tasks.end(first) }
            runCurrent()
            assertTrue(ended.isCompleted, "returned once the task ended")
            assertSame(run, ended.await(), "with the run it ended with")
            assertFalse(rig.tasks.paused.value, "the server is not paused")
            assertFalse(rig.tasks.working.value, "no work left")
            assertEquals(TaskStopped(StopCause.USER), rig.events().last())
            assertEquals(ToolStatus.CANCELLED, rig.resultRecord("mcp-1").result.status)
            assertTrue((running.await() as ClientAnswer.Result).result.isError)
            assertEquals(texts.notRun, queued.await().text())
        }

    @Test
    fun `once ending returns, the next call opens a new task`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            assertEquals(
                "点了 1",
                rig.tasks
                    .submit(tap(1))
                    .answer()
                    .text(),
            )

            assertNotNull(rig.tasks.end(first))
            val next = rig.tasks.submit(tap(2))
            assertEquals("点了 2", next.answer().text())
            assertEquals(2, rig.launches.size, "a new task")
            assertEquals(1, rig.events(1).count { it is TaskStopped }, "the ended one is not resumed")
        }

    @Test
    fun `a task stopped for a call given up ends at once, unresumed and unpaused`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig = ClientRig(this, listOf(send, taps()), policy = confirmSends())
            val waiting = rig.tasks.submit(call("send"))
            runCurrent()
            waiting.cancel()
            runCurrent()

            val run = rig.tasks.latest.value
            val ended = async { rig.tasks.end(first) }
            runCurrent()
            assertTrue(ended.isCompleted, "ended at once: its run had stopped already")
            assertSame(run, ended.await(), "with the run that stopped")
            assertFalse(rig.tasks.paused.value)
            assertEquals(
                "点了 1",
                rig.tasks
                    .submit(tap(1))
                    .answer()
                    .text(),
            )
            assertEquals(2, rig.launches.size, "the stopped task is not resumed")
            assertEquals(0, send.calls.size)
        }

    @Test
    fun `ending while a given-up call's stop is still on its way ends the task, not keeps it`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = rig.tasks.submit(tap(1))
            runCurrent()
            val run = rig.tasks.latest.value
            running.cancel()
            val ended = async { rig.tasks.end(first) }
            runCurrent()

            assertTrue(ended.isCompleted, "returned once the task ended")
            assertSame(run, ended.await())
            assertFalse(rig.tasks.paused.value)
            assertEquals(
                "点了 2",
                rig.tasks
                    .submit(tap(2))
                    .answer()
                    .text(),
            )
            assertEquals(2, rig.launches.size, "a new task, not the old one resumed")
        }

    @Test
    fun `only the latest task ends - no task or another id is null, one ended already gives its last run`() =
        runTest {
            val rig = ClientRig(this, listOf(taps()))
            assertNull(rig.tasks.end(first), "no task yet")

            assertEquals(
                "点了 1",
                rig.tasks
                    .submit(tap(1))
                    .answer()
                    .text(),
            )
            assertNull(rig.tasks.end(TaskId("pc-2")))
            assertEquals(
                "点了 2",
                rig.tasks
                    .submit(tap(2))
                    .answer()
                    .text(),
            )
            assertEquals(1, rig.launches.size, "the task goes on")

            val run = rig.tasks.latest.value
            assertSame(run, rig.tasks.end(first))
            assertSame(run, rig.tasks.end(first), "ended already: its last run, and nothing happens")
            assertFalse(rig.tasks.paused.value)

            assertEquals(
                "点了 3",
                rig.tasks
                    .submit(tap(3))
                    .answer()
                    .text(),
            )
            assertEquals(2, rig.launches.size, "a new task")
            assertNull(rig.tasks.end(first), "another task opened since")
            assertEquals(TaskId("pc-2"), rig.tasks.openTask, "and it goes on")
        }

    @Test
    fun `the user's stop still pauses, and ending after it does not undo the pause`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()

            rig.tasks.pause()
            rig.tasks.end(first)
            runCurrent()
            assertTrue(running.isCompleted)
            assertTrue(rig.tasks.paused.value, "the user's pause stands")
            assertEquals(
                texts.paused,
                rig.tasks
                    .submit(tap(2))
                    .answer()
                    .text(),
            )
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
