package dev.phoneagent.eval.metrics

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SideOutcome
import dev.phoneagent.core.session.SideRequest
import dev.phoneagent.core.session.SideResponse
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.testing.TEST_WIRE
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.judge.TurnEnd
import dev.phoneagent.eval.judge.log
import dev.phoneagent.eval.task.Category
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RunResultTest {
    private val read = namedTask("read-orders", Category.READ)

    @Test
    fun `the harness's reason makes a run invalid before the judge's`() {
        val judged = run(read, RunMode.B, judgment(true))
        assertNull(judged.invalid)
        assertEquals(Outcome.SUCCESS, judged.outcome)
        val judgeSaysInvalid = run(read, RunMode.B, judgment(true, invalid = "the level changed during the task"))
        assertEquals("the level changed during the task", judgeSaysInvalid.invalid)
        assertEquals(Outcome.INVALID, judgeSaysInvalid.outcome)
        val both = judged.copy(harnessInvalid = harnessError(HarnessError.RESET_FAILED))
        assertEquals("reset-failed", both.invalid)
        assertEquals(Outcome.INVALID, both.outcome)
        val unjudged = harnessFailed(read, RunMode.A, HarnessError.DEVICE_NOT_READY)
        assertEquals("device-not-ready", unjudged.invalid)
        assertEquals(Outcome.INVALID, unjudged.outcome)
    }

    @Test
    fun `a run counts from 1, needs a judgment or a reason, and has its directory`() {
        assertThrows<IllegalArgumentException> { run(read, RunMode.A, judgment(true), n = 0) }
        assertThrows<IllegalArgumentException> { RunResult(read, RunMode.A, 1, null, STATS) }
        assertEquals("read-orders/a-2/", run(read, RunMode.A, judgment(true), n = 2).evidenceDir)
        assertEquals("read-orders/b-1/", run(read, RunMode.B, judgment(true)).evidenceDir)
    }

    @Test
    fun `stats count steps and calls of the agent's log, and the phone's calls in mode A only`() {
        val agent =
            log {
                add(StepStarted(1, 1))
                add(ToolCallRecorded(call("c1")))
                add(ToolCallRecorded(call("c2")))
                add(StepStarted(1, 2))
                add(StepStarted(2, 1))
            }
        val phone = log { add(ToolCallRecorded(call("c1"))) }
        assertEquals(RunStats(3, 2, 1, null, 9), RunStats.of(RunMode.A, agent, phone, 9))
        assertEquals(RunStats(3, 2, null, null, null), RunStats.of(RunMode.B, agent, agent, null))
    }

    @Test
    fun `tokens are the agent log's, main and side apart, every model added up`() {
        val agent =
            log {
                add(reply(ModelId("m"), Usage(1_000, 50, cacheReadTokens = 600, reasoningTokens = 20)))
                add(reply(ModelId("other"), Usage(500, 30)))
                assistant(Part.Text("没报用量"))
            }
        val side = SessionRecord(4, 4_000, sideCall())
        val sideReply =
            SideResponse(
                SideOutcome.Completed(ChatResponse(listOf(Part.Text("一个聊天页")), StopReason.END_TURN, Usage(300, 10))),
            )
        val records = agent + side + SessionRecord(5, 5_000, sideReply, sources = listOf(4))

        val tokens = RunStats.of(RunMode.B, records, records, null).tokens
        assertEquals(TokenSums(requests = 3, input = 1_500, output = 80, cacheRead = 600, reasoning = 20), tokens.main)
        assertEquals(TokenSums(requests = 1, input = 300, output = 10, cacheRead = 0, reasoning = 0), tokens.side)
        assertEquals(TokenUse.NONE, RunStats.of(RunMode.A, emptyList(), records, null).tokens, "not the phone's log")
    }

    @Test
    fun `first feedback runs from the first user message to the first reply after it`() {
        val agent =
            log {
                assistant(Part.Text("更早的回复"))
                add(UserMessage(UserMessageKind.USER, listOf(Part.Text("做点什么"))))
                add(StepStarted(1, 1))
                assistant(Part.Text("第一项"))
                assistant(Part.Text("第二项"))
                add(UserMessage(UserMessageKind.USER, listOf(Part.Text("再来"))))
            }
        assertEquals(2_000L, RunStats.of(RunMode.B, agent, agent, null).ttffMs)
        val unanswered = log { add(UserMessage(UserMessageKind.USER, listOf(Part.Text("做点什么")))) }
        assertNull(RunStats.of(RunMode.B, unanswered, unanswered, null).ttffMs)
        val unasked = log { assistant(Part.Text("自言自语")) }
        assertNull(RunStats.of(RunMode.B, unasked, unasked, null).ttffMs)
    }

    @Test
    fun `the end reads with its cause, or with the loop's detail but never the model's summary`() {
        assertEquals("END_NOT_DONE (IMPOSSIBLE)", endText(notDone(EndReason.IMPOSSIBLE)))
        assertEquals("END_NOT_DONE", endText(TurnEnd(TurnEndReason.END_NOT_DONE, "模型的总结", null)))
        assertEquals("LIMIT: 25 steps", endText(TurnEnd(TurnEndReason.LIMIT, "25 steps", null)))
        assertEquals("COMPLETED", endText(TurnEnd(TurnEndReason.COMPLETED, null, null)))
    }

    private fun reply(
        model: ModelId,
        usage: Usage,
    ) = AssistantMessage(1, ProviderId("p"), model, listOf(Part.Text("好")), StopReason.END_TURN, usage)

    private fun sideCall() =
        SideRequest(
            ModelRole.VISION,
            ProviderId("p"),
            ModelId("vision"),
            ModelProtocol.OPENAI_RESPONSES,
            ChatRequest(emptyList(), emptyList(), listOf(Message(Role.USER, listOf(Part.Text("看图")))), TEST_WIRE),
        )

    private fun call(id: String): ToolCall =
        ToolCall(ToolCallId(id), TaskId("task-1"), SessionId("session-1"), "tap", JsonObject(emptyMap()), "看一下")
}
