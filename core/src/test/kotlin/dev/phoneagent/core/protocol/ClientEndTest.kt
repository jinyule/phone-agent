@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolControl
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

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

    @Test
    fun `who goes on as soon as the task ended finds its queued calls answered`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps(gate)))
            val running = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = rig.tasks.submit(tap(2))
            runCurrent()
            assertTrue(rig.tasks.working.value)

            // Resumed where the task ends, before the code that ended it goes on, as a waiter on
            // another thread may be.
            val inline = Executor(Runnable::run).asCoroutineDispatcher()
            val workingAsEnded = async(inline) { rig.tasks.end(first).let { rig.tasks.working.value } }
            runCurrent()
            assertFalse(workingAsEnded.await(), "no call left to answer as the end returned")
            assertEquals(texts.notRun, queued.answer().text())
            assertTrue((running.await() as ClientAnswer.Result).result.isError)
        }

    @Test
    fun `ending a task its idle deadline closed returns once its run ended its turn, not while it writes it`() =
        runTest {
            val held = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(taps()))
            assertEquals(
                "点了 1",
                rig.tasks
                    .submit(tap(1))
                    .answer()
                    .text(),
            )
            val run = rig.tasks.latest.value
            // The run's turn ends with the driver closed at the deadline; its last record waits.
            rig.storage.beforeAppendOf = { bytes ->
                if ("\"type\":\"turn/end\"" in bytes.decodeToString()) {
                    rig.storage.beforeAppendOf = {}
                    held.complete(Unit)
                    gate.await()
                }
            }
            try {
                advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
                runCurrent()
                assertTrue(held.isCompleted, "the run writes the end of its turn")
                assertNull(rig.tasks.openTask, "the task ended meanwhile")

                val ended = async { rig.tasks.end(first) }
                runCurrent()
                assertFalse(ended.isCompleted, "not while its run is still running")
                gate.complete(Unit)
                runCurrent()
                assertTrue(ended.isCompleted, "once it ended its turn")
                assertSame(run, ended.await())
                assertEquals(Phase.Done, run?.phase?.value, "where it ended")
            } finally {
                gate.complete(Unit)
            }
        }

    @Test
    fun `ending a task that ended already returns at once its last run where it ended, done or idle`() =
        runTest {
            val handOff =
                FakeTool("hand_to_user") { _, _ ->
                    ToolResult(
                        ToolStatus.OK,
                        listOf(Part.Text("交给用户")),
                        control = ToolControl.EndTurn(EndReason.BLOCKED, "交给用户"),
                    )
                }
            val ends =
                listOf(
                    // Its idle deadline passed: its turn ended with the driver's last answer.
                    Triple("idle", ClientConfig(), tap(1)) to Phase.Done,
                    // Its tool ended the turn, as handing it to the user does.
                    Triple("handed", ClientConfig(), call("hand_to_user")) to Phase.Done,
                    // It ran out of steps.
                    Triple("limit", ClientConfig(maxSteps = 1), tap(1)) to Phase.Idle,
                )
            for ((how, phase) in ends) {
                val (label, config, call) = how
                val rig = ClientRig(this, listOf(taps(), handOff), config = config)
                assertInstanceOf(ClientAnswer.Result::class.java, rig.tasks.submit(call).answer())
                advanceTimeBy(config.idleMs + 1)
                runCurrent()
                assertNull(rig.tasks.openTask, "$label: the task ended")
                val run = rig.tasks.latest.value
                assertEquals(phase, run?.phase?.value, label)

                val ended = async { rig.tasks.end(first) }
                runCurrent()
                assertTrue(ended.isCompleted, "$label: at once")
                assertSame(run, ended.await(), label)
            }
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
