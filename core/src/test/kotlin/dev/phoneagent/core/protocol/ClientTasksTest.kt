@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.CredentialKind
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ReasoningLevel
import dev.phoneagent.core.model.RequestSettings
import dev.phoneagent.core.model.WireProfile
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.ApprovalDecided
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.PromptWithdrawn
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolControl
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tools.SystemPrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The computer's tool calls as steps of one task of the real loop (D6, D8, D10). */
class ClientTasksTest {
    private val texts = ClientTexts()

    /** A WRITE tool `phone_tap` that records the `n` it was called with, held at [gate] when given. */
    private class Taps(
        val gate: CompletableDeferred<Unit>? = null,
    ) {
        val order = mutableListOf<Int>()
        val tool =
            FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to INTEGER)) { call, _ ->
                order +=
                    call.args
                        .getValue("n")
                        .jsonPrimitive.content
                        .toInt()
                gate?.await()
                ToolResult.ok("点了 ${order.last()}")
            }
    }

    private fun tap(
        n: Int,
        id: Long = n.toLong(),
    ) = call(
        "phone_tap",
        id,
        buildJsonObject {
            put("n", n)
            put("reason", "点第 $n 个")
        },
    )

    private fun ClientAnswer.result(): CallToolResult = (this as ClientAnswer.Result).result

    private fun CallToolResult.text(): String = content.joinToString("") { (it as ContentBlock.Text).text }

    /**
     * [call]'s answer, which must come without virtual time passing: awaiting one that does not
     * would let the scheduler run on to whatever timeout comes next.
     */
    private suspend fun TestScope.ran(
        rig: ClientRig,
        call: McpOutcome.Call,
    ): ClientAnswer {
        val answer = async { rig.tasks.submit(call).answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    /** [call]'s answer, which must be there already (see [ran]). */
    private suspend fun TestScope.answeredNow(call: ClientCall): ClientAnswer {
        val answer = async { call.answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    @Test
    fun `the first call opens a task, and its answer is its result in the log`() =
        runTest {
            val taps = Taps()
            val rig = ClientRig(this, listOf(taps.tool))
            val answer = ran(rig, tap(1)).result()

            val record = rig.resultRecord("mcp-1")
            assertEquals(CallToolResult.of(record, TaskId("pc-1")) { null }, answer)
            assertEquals("点了 1", answer.text())
            assertEquals(JsonPrimitive("pc-1"), answer.meta[CallToolResult.TASK])
            val events = rig.events()
            assertEquals(rig.settings, events.first())
            val opened = events.filterIsInstance<UserMessage>().single()
            assertEquals(UserMessageKind.USER, opened.kind)
            assertEquals(listOf(Part.Text("电脑通过 MCP 直接调用手机工具（客户端：pc-client）。")), opened.parts)
            val header = events.filterIsInstance<RequestHeader>().single()
            assertEquals(ModelProtocol.EXTERNAL, header.protocol)
            assertEquals(McpInstructions.blocks(SystemPrompt.SCREEN_FORMAT), header.system)
            assertEquals(listOf(taps.tool.def), header.tools)
            assertEquals(listOf("mcp-1"), events.filterIsInstance<PolicyVerdictRecorded>().map { it.callId.value })
        }

    @Test
    fun `a client without a name is named as such`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            ran(rig, tap(1).copy(client = null))
            val opened = rig.events().filterIsInstance<UserMessage>().single()
            assertEquals(listOf(Part.Text("电脑通过 MCP 直接调用手机工具（客户端：未说明）。")), opened.parts)
        }

    @Test
    fun `calls sent together run one at a time in the order they came, each judged by the policy`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val taps = Taps(gate)
            val rig = ClientRig(this, listOf(taps.tool))
            val handles = (1..3).map { n -> rig.tasks.submit(tap(n)) }
            val answers = handles.map { async { it.answer() } }
            runCurrent()
            assertEquals(listOf(1), taps.order, "the second waits while the first runs")
            assertNull(handles[0].waitingFor, "running, not waiting for anyone")

            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(1, 2, 3), taps.order)
            assertEquals((1..3).map { "点了 $it" }, answers.map { it.await().result().text() })
            val events = rig.events()
            assertEquals(
                listOf("mcp-1", "mcp-2", "mcp-3"),
                events.filterIsInstance<PolicyVerdictRecorded>().map { it.callId.value },
            )
            assertEquals(1, rig.launches.size, "one task")
        }

    @Test
    fun `a refused call answers exactly what the log holds for it`() =
        runTest {
            val taps = Taps()
            val refuse = Verdict.Refuse("rule-x", "这一步不允许。")
            val policy =
                PolicyEngine { call, _, _ ->
                    if (call.args["n"] ==
                        JsonPrimitive(2)
                    ) {
                        refuse
                    } else {
                        Verdict.Allow
                    }
                }
            val rig = ClientRig(this, listOf(taps.tool), policy = policy)
            ran(rig, tap(1))
            val refused = ran(rig, tap(2)).result()

            val record = rig.resultRecord("mcp-2")
            assertEquals(ToolStatus.REFUSED, record.result.status)
            assertEquals(CallToolResult.of(record, TaskId("pc-1")) { null }, refused)
            assertTrue(refused.isError)
            assertEquals("这一步不允许。", refused.text())
            assertEquals(listOf(1), taps.order, "the refused call never ran")
        }

    @Test
    fun `a confirmation nobody answers expires at the task's wait, and the call answers what the log holds`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val wait = ClientConfig.DEFAULT_WAIT_FOR_USER_MS / 30
            val config = ClientConfig(waitForUserMs = wait)
            val rig = ClientRig(this, listOf(send), policy = confirmSends(), config = config)
            val answer = async { rig.tasks.submit(call("send")).answer() }
            runCurrent()
            advanceTimeBy(wait - 1)
            runCurrent()
            assertFalse(answer.isCompleted, "still waiting for the user")

            advanceTimeBy(2)
            runCurrent()
            assertTrue(answer.isCompleted, "expired at the wait")
            val expired = answer.await().result()
            assertEquals(
                ConfirmResult.EXPIRED,
                rig
                    .events()
                    .filterIsInstance<ApprovalDecided>()
                    .single()
                    .result,
            )
            assertEquals(CallToolResult.of(rig.resultRecord("mcp-1"), TaskId("pc-1")) { null }, expired)
            assertTrue(expired.isError)
            assertTrue(send.calls.isEmpty(), "never sent")
        }

    @Test
    fun `a call beyond the queue is refused at once`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(Taps(gate).tool), config = ClientConfig(queueLimit = 1))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val second = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()
            val third = rig.tasks.submit(tap(3))
            assertNull(third.waitingFor)
            third.cancel()
            val refused = answeredNow(third).result()
            assertEquals(texts.queueFull, refused.text())
            assertTrue(refused.isError)
            assertEquals(emptyMap<String, Any>(), refused.meta)

            gate.complete(Unit)
            runCurrent()
            assertEquals("点了 1", first.await().result().text())
            assertEquals("点了 2", second.await().result().text())
        }

    @Test
    fun `an idle task ends with its final answer, and the next call opens another`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            ran(rig, tap(1))
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()
            val first = rig.events(1)
            assertEquals(TurnEndReason.COMPLETED, first.filterIsInstance<TurnEnded>().single().reason)
            assertEquals(listOf(Part.Text(texts.idleEnd)), first.filterIsInstance<AssistantMessage>().last().parts)

            val next = ran(rig, tap(2)).result()
            assertEquals(2, rig.launches.size)
            assertEquals(JsonPrimitive("pc-2"), next.meta[CallToolResult.TASK])
            assertEquals(JsonPrimitive("mcp-1"), next.meta[CallToolResult.CALL], "numbered per task")
        }

    @Test
    fun `a queued call given up leaves the queue and never runs`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val taps = Taps(gate)
            val rig = ClientRig(this, listOf(taps.tool))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val second = rig.tasks.submit(tap(2))
            runCurrent()
            second.cancel()
            runCurrent()

            gate.complete(Unit)
            runCurrent()
            val answered = rig.tasks.submit(tap(3))
            runCurrent()
            first.await()
            val third = answered.answer().result()
            answered.cancel()
            runCurrent()
            assertEquals(listOf(1, 3), taps.order)
            assertEquals(JsonPrimitive("mcp-2"), third.meta[CallToolResult.CALL])
            assertTrue(rig.events().none { it is TaskStopped }, "giving up an answered call stops nothing")
            assertFalse(rig.tasks.paused.value)
        }

    @Test
    fun `giving up a call answered already leaves the call running now alone`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig = ClientRig(this, listOf(send, Taps().tool), policy = confirmSends())
            val answered = rig.tasks.submit(tap(1))
            runCurrent()
            assertEquals("点了 1", answered.answer().result().text())
            val waiting = rig.tasks.submit(call("send", 2))
            runCurrent()
            assertEquals(WaitReason.USER, waiting.waitingFor)

            answered.cancel()
            runCurrent()
            assertTrue(rig.events().none { it is TaskStopped || it is PromptWithdrawn }, "the send still waits")
            assertEquals(WaitReason.USER, waiting.waitingFor)
        }

    @Test
    fun `a running call given up stops the run, and the next call resumes the same task`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig = ClientRig(this, listOf(send, Taps().tool), policy = confirmSends())
            val handle = rig.tasks.submit(call("send"))
            runCurrent()
            assertEquals(WaitReason.USER, handle.waitingFor)

            handle.cancel()
            runCurrent()
            val stopped = rig.events()
            assertTrue(stopped.any { it is PromptWithdrawn }, "the card is withdrawn")
            val cancelled = rig.resultRecord("mcp-1")
            assertEquals(ToolStatus.CANCELLED, cancelled.result.status)
            assertEquals(TaskStopped(StopCause.USER), stopped.last())
            assertTrue(send.calls.isEmpty(), "never sent")
            assertFalse(rig.tasks.paused.value, "the client's own stop does not pause")

            val next = ran(rig, tap(1)).result()
            assertEquals("点了 1", next.text())
            assertEquals(1, rig.launches.size, "the same task")
            val resumed = rig.events()
            val after = resumed.drop(stopped.size)
            assertTrue(after.first() is SessionResumed)
            assertEquals(listOf(Part.Text(texts.continued)), after.filterIsInstance<UserMessage>().single().parts)
            assertEquals(JsonPrimitive("mcp-2"), next.meta[CallToolResult.CALL])
        }

    @Test
    fun `calls queued behind a call given up run right after it, in a resumed run`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val taps = Taps()
            val rig = ClientRig(this, listOf(send, taps.tool), policy = confirmSends())
            val waiting = rig.tasks.submit(call("send"))
            runCurrent()
            val queued = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()

            waiting.cancel()
            runCurrent()
            assertEquals("点了 1", queued.await().result().text())
            assertEquals(1, rig.launches.size)
            assertTrue(rig.events().any { it is SessionResumed })
        }

    @Test
    fun `a call is answered when it is waited for, and the wait is over once it is`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig = ClientRig(this, listOf(send), policy = confirmSends())
            val handle = rig.tasks.submit(call("send"))
            assertNull(handle.waitingFor, "queued")
            val answer = async { handle.answer() }
            runCurrent()
            val asked = rig.events().filterIsInstance<ApprovalAsked>().single()

            val loop = rig.tasks.latest.value!!
            assertTrue(loop.answer(asked.promptId, UserReply.Approve))
            runCurrent()
            assertEquals("done", answer.await().result().text())
            assertEquals(1, send.calls.size)
            assertNull(handle.waitingFor, "answered")
        }

    @Test
    fun `the user stopping the task on the phone ends it and pauses the computer's calls`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val taps = Taps(gate)
            val rig = ClientRig(this, listOf(taps.tool))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()

            rig.tasks.pause()
            runCurrent()
            assertTrue(rig.tasks.paused.value)
            val stopped = rig.resultRecord("mcp-1")
            assertEquals(ToolStatus.CANCELLED, stopped.result.status)
            assertEquals(CallToolResult.of(stopped, TaskId("pc-1")) { null }, first.await().result())
            assertEquals(texts.paused, queued.await().result().text())
            assertEquals(texts.paused, ran(rig, tap(3)).result().text())
            assertEquals(listOf(1), taps.order)

            gate.complete(Unit)
            rig.tasks.allow()
            assertEquals("点了 4", ran(rig, tap(4)).result().text())
            assertEquals(2, rig.launches.size, "a new task")
        }

    @Test
    fun `pausing from the phone stops a running task, and one stopped for a client alike`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig = ClientRig(this, listOf(send, Taps().tool), policy = confirmSends())
            val waiting = rig.tasks.submit(call("send"))
            runCurrent()
            waiting.cancel()
            runCurrent()
            rig.tasks.pause()
            rig.tasks.allow()
            ran(rig, tap(1))
            assertEquals(2, rig.launches.size, "the stopped task is not resumed")

            rig.tasks.pause()
            runCurrent()
            assertEquals(TaskStopped(StopCause.USER), rig.events(2).last())
            assertEquals(texts.paused, ran(rig, tap(2)).result().text())
        }

    @Test
    fun `a task that reaches its step limit ends, and what was queued is not run`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val taps = Taps(gate)
            val rig = ClientRig(this, listOf(taps.tool), config = ClientConfig(maxSteps = 1))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            assertEquals("点了 1", first.await().result().text())
            assertEquals(texts.notRun, queued.await().result().text())
            assertEquals(
                TurnEndReason.LIMIT,
                rig
                    .events()
                    .filterIsInstance<TurnEnded>()
                    .single()
                    .reason,
            )
            assertEquals("点了 3", ran(rig, tap(3)).result().text())
            assertEquals(2, rig.launches.size)
        }

    @Test
    fun `closing stops the task as a shutdown and refuses what comes later`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val rig = ClientRig(this, listOf(Taps(gate).tool))
            val first = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()

            rig.tasks.close()
            runCurrent()
            assertEquals(TaskStopped(StopCause.SHUTDOWN), rig.events().last())
            assertTrue(first.await().result().isError)
            assertEquals(texts.notRun, queued.await().result().text())
            assertEquals(texts.notRun, ran(rig, tap(3)).result().text())
            assertFalse(rig.tasks.paused.value)
        }

    @Test
    fun `closing without a task only refuses later calls`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            rig.tasks.close()
            assertEquals(texts.notRun, ran(rig, tap(1)).result().text())
            assertTrue(rig.launches.isEmpty())
            rig.tasks.pause()
            assertTrue(rig.tasks.paused.value)
        }

    @Test
    fun `a call that comes as the idle wait runs out still runs in the task`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            ran(rig, tap(1))
            val late =
                async {
                    delay(ClientConfig.DEFAULT_IDLE_MS)
                    rig.tasks.submit(tap(2)).answer()
                }
            val answer = late.await().result()
            assertEquals("点了 2", answer.text())
            assertEquals(JsonPrimitive("pc-1"), answer.meta[CallToolResult.TASK])
            assertEquals(JsonPrimitive("mcp-2"), answer.meta[CallToolResult.CALL])
            assertEquals(1, rig.launches.size)
        }

    @Test
    fun `a call whose tool ends the turn ends the task, and what was queued is not run`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val end =
                FakeTool("give_up") { _, _ ->
                    gate.await()
                    ToolResult(
                        ToolStatus.OK,
                        listOf(Part.Text("放弃了")),
                        control = ToolControl.EndTurn(EndReason.BLOCKED, "被拦住了"),
                    )
                }
            val rig = ClientRig(this, listOf(end, Taps().tool))
            val first = async { rig.tasks.submit(call("give_up")).answer() }
            runCurrent()
            val queued = async { rig.tasks.submit(tap(2)).answer() }
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            assertTrue(first.isCompleted && queued.isCompleted, "both answered once the turn ended")
            assertEquals(CallToolResult.of(rig.resultRecord("mcp-1"), TaskId("pc-1")) { null }, first.await().result())
            assertEquals(texts.notRun, queued.await().result().text())
            assertEquals(
                TurnEndReason.END_NOT_DONE,
                rig
                    .events()
                    .filterIsInstance<TurnEnded>()
                    .single()
                    .reason,
            )
            assertEquals("点了 3", ran(rig, tap(3)).result().text())
            assertEquals(2, rig.launches.size)
        }

    @Test
    fun `pausing after the task ended only pauses`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            ran(rig, tap(1))
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()
            val ended = rig.events()
            rig.tasks.pause()
            runCurrent()
            assertTrue(rig.tasks.paused.value)
            assertEquals(ended, rig.events())
        }

    @Test
    fun `the phone pausing as a client gives its waiting call up pauses, in either order`() =
        runTest {
            for (phoneFirst in listOf(true, false)) {
                val send = FakeTool("send", risk = RiskClass.OUTWARD)
                val look = FakeTool("look")
                val rig = ClientRig(this, listOf(send, look), policy = confirmSends())
                val waiting = rig.tasks.submit(call("send"))
                runCurrent()
                assertEquals(WaitReason.USER, waiting.waitingFor, "on the card")
                if (phoneFirst) {
                    rig.tasks.pause()
                    waiting.cancel()
                } else {
                    waiting.cancel()
                    rig.tasks.pause()
                }
                runCurrent()
                val order = if (phoneFirst) "the phone first" else "the client first"
                assertTrue(rig.tasks.paused.value, order)
                assertEquals(listOf(TaskStopped(StopCause.USER)), rig.events().filterIsInstance<TaskStopped>(), order)
                assertEquals(ClientAnswer.GivenUp, waiting.answer(), order)
                assertEquals(texts.paused, ran(rig, call("look", 2)).result().text(), order)
                assertEquals(emptyList<Any>(), look.calls, order)
                rig.tasks.allow()
                ran(rig, call("look", 3))
                assertEquals(1, look.calls.size, order)
                assertEquals(2, rig.launches.size, "$order: the task ended, a new one opens")
                rig.tasks.close()
                runCurrent()
            }
        }

    @Test
    fun `a stop straight on the run pauses too when no call was given up then`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            ran(rig, tap(1))
            rig.tasks.latest.value!!
                .stop(StopCause.USER)
            runCurrent()
            assertTrue(rig.tasks.paused.value, "not the phone's way (pause), but no call to mistake it for")
            assertEquals(texts.paused, ran(rig, tap(2)).result().text())
        }

    @Test
    fun `pausing while a client's stop is under way ends the task`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig = ClientRig(this, listOf(send, Taps().tool), policy = confirmSends())
            val waiting = rig.tasks.submit(call("send"))
            runCurrent()
            val queued = async { rig.tasks.submit(tap(1)).answer() }
            runCurrent()

            waiting.cancel()
            rig.tasks.pause()
            runCurrent()
            assertTrue(rig.tasks.paused.value)
            assertEquals(texts.paused, queued.await().result().text())
            assertEquals(listOf(TaskStopped(StopCause.USER)), rig.events().filterIsInstance<TaskStopped>())
            rig.tasks.allow()
            assertEquals("点了 2", ran(rig, tap(2)).result().text())
            assertEquals(2, rig.launches.size, "not resumed: a new task")
        }

    @Test
    fun `the driver is the computer, and refuses a request it did not prepare`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool), config = ClientConfig(vision = false))
            ran(rig, tap(1))
            val driver = rig.models.single()
            assertEquals(
                ModelInfo(
                    ProviderId("mcp"),
                    ModelId("client"),
                    ModelProtocol.EXTERNAL,
                    ModelCapabilities(
                        tools = true,
                        vision = false,
                        contextTokens = 1_000_000,
                        reasoningLevels = emptyList(),
                    ),
                ),
                driver.info,
            )
            assertEquals(
                RequestSettings(null, WireProfile(1, CredentialKind.NONE)),
                driver.prepare(ReasoningLevel.MEDIUM),
            )
            val other = ChatRequest(emptyList(), emptyList(), emptyList(), WireProfile(2, CredentialKind.NONE))
            val outcome: Any =
                try {
                    driver.complete(other) {}
                } catch (refused: ModelError.InvalidRequest) {
                    refused
                }
            assertTrue(outcome is ModelError.InvalidRequest, "$outcome")
        }

    @Test
    fun `an unattended task refuses what needs confirming at once`() =
        runTest {
            val send = FakeTool("send", risk = RiskClass.OUTWARD)
            val rig =
                ClientRig(
                    this,
                    listOf(send),
                    policy = confirmSends(),
                    settings = TaskStarted(dev.phoneagent.core.policy.SecurityLevel.STANDARD, unattended = true),
                )
            val answer = ran(rig, call("send")).result()
            assertTrue(answer.isError)
            assertEquals(
                dev.phoneagent.core.agent
                    .LoopTexts()
                    .confirmUnavailable,
                answer.text(),
            )
            assertTrue(send.calls.isEmpty())
        }

    @Test
    fun `no result can be shown when the log cannot be read or lacks it`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool))
            val handle = rig.tasks.submit(tap(1))
            runCurrent()
            rig.storage.files.remove("sessions/pc1/session.jsonl")
            assertEquals(INTERNAL_ERROR, handle.answer(), "the log is gone once the call ran")

            val failing = ClientRig(this, listOf(Taps().tool))
            ran(failing, tap(1))
            failing.storage.failAppend = true
            assertEquals(INTERNAL_ERROR, ran(failing, tap(2)), "stopped before its result was written")
        }

    @Test
    fun `the calls of one task read each line of the log once, not the whole log per call`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool), replay = false)
            val calls = 30
            for (n in 1..calls) assertEquals("点了 $n", ran(rig, tap(n)).result().text())
            val log = rig.files(1).log.value
            val read = rig.storage.linesRead.getValue(log)
            val lines = rig.storage.text(log).count { it == '\n' }
            assertTrue(read <= lines, "$read lines read for $calls calls; the log has $lines")
        }

    @Test
    fun `a call's answer asked after a later call's read past its result comes from what was read`() =
        runTest {
            val rig = ClientRig(this, listOf(Taps().tool), replay = false)
            val first = rig.tasks.submit(tap(1))
            val second = rig.tasks.submit(tap(2))
            runCurrent()
            assertEquals("点了 2", answeredNow(second).result().text())
            val log = rig.files(1).log.value
            val read = rig.storage.linesRead.getValue(log)
            assertEquals("点了 1", answeredNow(first).result().text())
            assertEquals(read, rig.storage.linesRead.getValue(log), "nothing read again")
            assertEquals(
                CallToolResult.of(rig.resultRecord("mcp-1"), TaskId("pc-1")) { null },
                answeredNow(first).result(),
            )
        }

    /** Asks once to confirm each `send` (the re-check after an approval allows it). */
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

    private companion object {
        val INTEGER = buildJsonObject { put("type", "integer") }
        val INTERNAL_ERROR = ClientAnswer.Failed(JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))
    }
}
