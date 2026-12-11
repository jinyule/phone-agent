@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.agent.awaitPhase
import dev.phoneagent.core.agent.text
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.ReasoningKind
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.AskResult
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Question
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.QuestionAnswered
import dev.phoneagent.core.session.QuestionAsked
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.Golden
import dev.phoneagent.core.testing.TEST_WIRE
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TaskReportTest {
    @Test
    fun `each phase is a state`() {
        val log = log(TaskStarted(SecurityLevel.STANDARD, unattended = false))
        val states =
            listOf(
                Phase.Running(1, 1) to TaskReport.State.RUNNING,
                Phase.Waiting(WaitReason.LOCK, null) to TaskReport.State.WAITING_FOR_USER,
                Phase.Done to TaskReport.State.DONE,
                Phase.Idle to TaskReport.State.IDLE,
                Phase.Stopped(StopCause.USER) to TaskReport.State.STOPPED,
            )
        for ((phase, state) in states) assertEquals(state, TaskReport.of(log, phase).state, "$phase")
    }

    @Test
    fun `a wait names what the user is asked for - a confirmation, a question, a handoff, unlocking`() {
        val log =
            log(
                ApprovalAsked(PromptId("p1"), CARD, expiresAt = 9_000),
                QuestionAsked(PromptId("p2"), ToolCallId("c2"), Question("哪一个？")),
                HandoffStarted(PromptId("p3"), HandoffKind.LOGIN, "请登录"),
            )
        val waits =
            listOf(
                Phase.Waiting(WaitReason.USER, PromptId("p1")) to TaskReport.Waiting.CONFIRM,
                Phase.Waiting(WaitReason.USER, PromptId("p2")) to TaskReport.Waiting.QUESTION,
                Phase.Waiting(WaitReason.HANDOFF, PromptId("p3")) to TaskReport.Waiting.HANDOFF,
                Phase.Waiting(WaitReason.LOCK, null) to TaskReport.Waiting.UNLOCK,
            )
        for ((phase, waiting) in waits) assertEquals(waiting, TaskReport.of(log, phase).waitingFor, "$phase")
    }

    @Test
    fun `a prompt is told apart by its own record, not by the latest one of either kind`() {
        val asked =
            log(
                QuestionAsked(PromptId("p1"), ToolCallId("c1"), Question("哪一个？")),
                ApprovalAsked(PromptId("p2"), CARD, expiresAt = 9_000),
            )
        assertEquals(TaskReport.Waiting.QUESTION, waitingFor(asked, "p1"))
        val answered =
            log(
                ApprovalAsked(PromptId("p1"), CARD, expiresAt = 9_000),
                QuestionAsked(PromptId("p2"), ToolCallId("c2"), Question("哪一个？")),
            )
        assertEquals(TaskReport.Waiting.CONFIRM, waitingFor(answered, "p1"))
    }

    @Test
    fun `a wait for the user whose prompt the log lacks names nothing`() {
        val log =
            log(
                ApprovalAsked(PromptId("p1"), CARD, expiresAt = 9_000),
                QuestionAsked(PromptId("p2"), ToolCallId("c2"), Question("哪一个？")),
            )
        val report = TaskReport.of(log, Phase.Waiting(WaitReason.USER, PromptId("p9")))
        assertEquals(TaskReport.State.WAITING_FOR_USER, report.state)
        assertNull(report.waitingFor)
        assertNull(TaskReport.of(log, Phase.Waiting(WaitReason.USER, null)).waitingFor)
    }

    @Test
    fun `a stopped run names its cause, the server closing as a shutdown`() {
        val log = log(TaskStarted(SecurityLevel.STANDARD, unattended = false))
        val causes =
            listOf(
                StopCause.USER to TaskReport.Stop.USER,
                StopCause.SHUTDOWN to TaskReport.Stop.SHUTDOWN,
                StopCause.LIMIT to TaskReport.Stop.LIMIT,
                StopCause.ERROR to TaskReport.Stop.ERROR,
                StopCause.SERVER_CLOSED to TaskReport.Stop.SHUTDOWN,
            )
        assertEquals(StopCause.entries.toSet(), causes.map { it.first }.toSet(), "every cause")
        for ((cause, stop) in causes) {
            assertEquals(stop, TaskReport.of(log, Phase.Stopped(cause)).stopCause, "$cause")
        }
    }

    @Test
    fun `only a wait has waitingFor and only a stop has stopCause`() {
        val log = log(ApprovalAsked(PromptId("p1"), CARD, expiresAt = 9_000))
        for (phase in listOf(Phase.Running(1, 1), Phase.Done, Phase.Idle, Phase.Stopped(StopCause.USER))) {
            assertNull(TaskReport.of(log, phase).waitingFor, "$phase")
        }
        for (phase in listOf(Phase.Running(1, 1), Phase.Done, Phase.Idle, Phase.Waiting(WaitReason.LOCK, null))) {
            assertNull(TaskReport.of(log, phase).stopCause, "$phase")
        }
    }

    @Test
    fun `the last turn's end, none while it is open or before the first`() {
        assertNull(TaskReport.of(log(), Phase.Idle).turnEnd)
        val ended = completedTurn(1, "第一轮的回答")
        assertEquals(TurnEndReason.COMPLETED, TaskReport.of(log(*ended), Phase.Done).turnEnd)
        val open = log(*ended, TurnStarted(2), StepStarted(2, 1))
        val report = TaskReport.of(open, Phase.Running(2, 1))
        assertNull(report.turnEnd)
        assertNull(report.answer, "an earlier turn's answer is not the task's")
        for (reason in TurnEndReason.entries) {
            val log = log(TurnStarted(1), TurnEnded(1, reason, "细节"))
            assertEquals(reason, TaskReport.of(log, Phase.Idle).turnEnd)
        }
    }

    @Test
    fun `the answer is the text of the reply that completed the last turn`() {
        val reply =
            AssistantMessage(
                attempt = 1,
                provider = PROVIDER,
                model = MODEL,
                parts =
                    listOf(
                        Part.Reasoning(PROVIDER, MODEL, ReasoningKind.ANTHROPIC_THINKING, JsonNull, "想一想"),
                        Part.Text("余额是"),
                        Part.Text("12.50 元。"),
                    ),
                stopReason = StopReason.END_TURN,
            )
        val log =
            log(
                *completedTurn(1, "旧的回答"),
                TurnStarted(2),
                StepStarted(2, 1),
                reply,
                TurnEnded(2, TurnEndReason.COMPLETED),
            )
        assertEquals("余额是\n12.50 元。", TaskReport.of(log, Phase.Done).answer)
    }

    @Test
    fun `end_not_done gives its summary, every other end no answer`() {
        val reply = AssistantMessage(1, PROVIDER, MODEL, listOf(Part.Text("不该给")), StopReason.END_TURN)
        val notDone = log(TurnStarted(1), reply, TurnEnded(1, TurnEndReason.END_NOT_DONE, "找不到这个联系人"))
        assertEquals("找不到这个联系人", TaskReport.of(notDone, Phase.Done).answer)
        for (reason in TurnEndReason.entries - TurnEndReason.COMPLETED - TurnEndReason.END_NOT_DONE) {
            val log = log(TurnStarted(1), reply, TurnEnded(1, reason, "细节"))
            assertNull(TaskReport.of(log, Phase.Idle).answer, "$reason")
        }
        val noReply = log(TurnStarted(1), TurnEnded(1, TurnEndReason.COMPLETED))
        assertNull(TaskReport.of(noReply, Phase.Done).answer)
    }

    @Test
    fun `steps and requests count the whole task - every reply and failed attempt, no retry notes`() {
        val log =
            log(
                TurnStarted(1),
                StepStarted(1, 1),
                HEADER,
                AssistantAttempt(1, ModelErrorKind.RATE_LIMITED, "slow down"),
                RequestRetry(2, 1_000, ModelErrorKind.RATE_LIMITED),
                AssistantMessage(2, PROVIDER, MODEL, listOf(Part.Text("好")), StopReason.END_TURN),
                StepEnded(1, 1, StepOutcome.COMPLETED),
                TurnEnded(1, TurnEndReason.COMPLETED),
                TurnStarted(2),
                StepStarted(2, 1),
                AssistantMessage(1, PROVIDER, MODEL, listOf(Part.Text("半")), stopReason = null, interrupted = true),
                StepEnded(2, 1, StepOutcome.CANCELLED),
                StepStarted(2, 2),
            )
        val report = TaskReport.of(log, Phase.Running(2, 2))
        assertEquals(3, report.steps)
        assertEquals(3, report.requests)
    }

    @Test
    fun `started when the log was created, updated when it was last written`() {
        val log = log(TaskStarted(SecurityLevel.STANDARD, unattended = false), TurnStarted(1))
        val report = TaskReport.of(log, Phase.Running(1, 1))
        assertEquals(CREATED, report.startedAt)
        assertEquals(CREATED + 20, report.updatedAt)
        assertEquals(CREATED, TaskReport.of(log(), Phase.Idle).updatedAt)
        assertEquals(TaskId("task-7"), report.taskId)
    }

    @Test
    fun `nothing the phone showed or did reaches the report - only the final answer`() {
        val secrets = listOf("SECRET-ARGS", "SECRET-RESULT", "SECRET-CARD", "SECRET-QUESTION", "SECRET-REPLY")
        val log =
            log(
                UserMessage(UserMessageKind.USER, listOf(Part.Text("查余额"))),
                TurnStarted(1),
                StepStarted(1, 1),
                AssistantMessage(
                    1,
                    PROVIDER,
                    MODEL,
                    listOf(Part.Text("先看看"), Part.ToolCall(ToolCallId("c1"), "phone_tap", """{"x":"SECRET-ARGS"}""")),
                    StopReason.TOOL_USE,
                ),
                ApprovalAsked(PromptId("p1"), CARD.copy(content = "SECRET-CARD"), expiresAt = 9_000),
                QuestionAsked(PromptId("p2"), ToolCallId("c1"), Question("SECRET-QUESTION")),
                QuestionAnswered(PromptId("p2"), AskResult.Answered("SECRET-REPLY")),
                HandoffStarted(PromptId("p3"), HandoffKind.LOGIN, "SECRET-CARD"),
                ToolResultRecorded(ToolCallId("c1"), "phone_tap", ToolResult.ok("SECRET-RESULT")),
                StepEnded(1, 1, StepOutcome.COMPLETED),
                StepStarted(1, 2),
                AssistantMessage(1, PROVIDER, MODEL, listOf(Part.Text("做完了")), StopReason.END_TURN),
                StepEnded(1, 2, StepOutcome.COMPLETED),
                TurnEnded(1, TurnEndReason.COMPLETED),
            )
        val wire = TaskReport.of(log, Phase.Done).encode()
        for (secret in secrets) assertFalse(secret in wire, "$secret in $wire")
        assertFalse("先看看" in wire, wire)
        assertEquals("做完了", TaskReport.decode(wire).answer)
    }

    @Test
    fun `a task the loop ran - its log and phase give the report`() =
        runTest {
            val model =
                FakeChatModel()
                    .calls(FakeChatModel.call("c1", "fake_read", """{"reason":"看看"}"""))
                    .answers("余额是 12.50 元。")
            val read = FakeTool("fake_read", run = { _, _ -> ToolResult.ok("SECRET-RESULT") })
            val harness = LoopHarness(this, model, tools = listOf(read))
            val runtime = harness.start()
            runtime.followup(text("查余额"))
            advanceUntilIdle()
            runtime.awaitPhase(Phase.Done)
            val report = TaskReport.of(SessionStore.read(harness.files), runtime.phase.value)
            assertEquals(TaskReport.State.DONE, report.state)
            assertEquals(TurnEndReason.COMPLETED, report.turnEnd)
            assertEquals("余额是 12.50 元。", report.answer)
            assertEquals(2, report.steps)
            assertEquals(2, report.requests)
            assertEquals(LoopHarness.TASK, report.taskId)
            assertFalse("SECRET-RESULT" in report.encode())
        }

    @Test
    fun `a reply cut by a model error and its failed attempt are one request`() =
        runTest {
            val model =
                FakeChatModel()
                    .fails(ModelError.Server(503, "unavailable"), delivered = "余额是")
                    .answers("余额是 12.50 元。")
            val harness = LoopHarness(this, model)
            val runtime = harness.start()
            runtime.followup(text("查余额"))
            advanceUntilIdle()
            runtime.awaitPhase(Phase.Idle)
            val failed = SessionStore.read(harness.files)
            val events = failed.records.map { it.event }
            val cut = events.filterIsInstance<AssistantMessage>().single()
            assertEquals(cut.attempt, events.filterIsInstance<AssistantAttempt>().single().attempt, "two records")
            assertEquals(1, TaskReport.of(failed, runtime.phase.value).requests)
            runtime.followup(text("再查一次"))
            advanceUntilIdle()
            runtime.awaitPhase(Phase.Done)
            assertEquals(2, model.requests.size)
            assertEquals(2, TaskReport.of(SessionStore.read(harness.files), runtime.phase.value).requests)
        }

    @Test
    fun `a completed turn without a reply of its own has no answer, not an earlier turn's`() {
        val codec = SessionCodec()
        val written =
            log(
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                *completedTurn(1, "第一轮的回答"),
                TurnStarted(2),
                TurnEnded(2, TurnEndReason.COMPLETED),
            )
        val text =
            buildString {
                appendLine(codec.encodeHeader(written.header))
                written.records.forEach { appendLine(codec.encode(it)) }
            }
        val report = TaskReport.of(codec.read(text.encodeToByteArray()), Phase.Done)
        assertEquals(TurnEndReason.COMPLETED, report.turnEnd)
        assertNull(report.answer)
        val unopened =
            log(
                AssistantMessage(1, PROVIDER, MODEL, listOf(Part.Text("哪一轮的？")), StopReason.END_TURN),
                TurnEnded(1, TurnEndReason.COMPLETED),
            )
        assertNull(TaskReport.of(unopened, Phase.Done).answer, "a turn the log does not open holds no reply")
    }

    @Test
    fun `on the wire - one compact object, every field there but timedOut, which task_wait sets`() {
        val report = sample(timedOut = null)
        assertEquals(
            """{"taskId":"task-7","state":"waiting_for_user","waitingFor":"confirm","stopCause":null,""" +
                """"turnEnd":null,"answer":null,"steps":3,"requests":4,"startedAt":1000,"updatedAt":2000}""",
            report.encode(),
        )
        assertEquals(Json.parseToJsonElement(report.encode()), report.toJson())
        val waited = sample(timedOut = true).toJson()
        assertEquals(Json.parseToJsonElement("true"), waited["timedOut"])
        assertEquals(Json.parseToJsonElement("false"), sample(timedOut = false).toJson()["timedOut"])
    }

    @Test
    fun `a client's own format that writes defaults writes timedOut as null, and reads it back`() {
        val report = sample(timedOut = null)
        val text = WITH_DEFAULTS.encodeToString(serializer<TaskReport>(), report)
        assertEquals(JsonNull, Json.parseToJsonElement(text).jsonObject["timedOut"])
        assertEquals(report, TaskReport.decode(text))
    }

    @Test
    fun `a client reads a report back, skipping fields it does not know`() {
        for (report in listOf(sample(timedOut = null), sample(timedOut = true), STOPPED_SAMPLE)) {
            assertEquals(report, TaskReport.decode(report.encode()))
        }
        val later = JsonObject(sample(timedOut = null).toJson() + ("newField" to Json.parseToJsonElement("1")))
        assertEquals(sample(timedOut = null), TaskReport.decode(later.toString()))
        assertThrows<IllegalArgumentException> { TaskReport.decode("""{"taskId":"t"}""") }
        assertThrows<IllegalArgumentException> { TaskReport.decode("not json") }
        val upperCase = STOPPED_SAMPLE.encode().replace("\"user\"", "\"USER\"")
        assertThrows<IllegalArgumentException> { TaskReport.decode(upperCase) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `golden - one report of each state`() {
        val pretty =
            Json {
                prettyPrint = true
                prettyPrintIndent = "  "
            }
        val done = log(*completedTurn(1, "闹钟定好了：明早 7:30。"))
        val notDone = log(TurnStarted(1), TurnEnded(1, TurnEndReason.END_NOT_DONE, "找不到这个联系人。"))
        val cases =
            listOf(
                "running" to TaskReport.of(log(TurnStarted(1), StepStarted(1, 1)), Phase.Running(1, 1)),
                "running, task_wait timed out" to
                    TaskReport.of(log(TurnStarted(1), StepStarted(1, 1)), Phase.Running(1, 1)).copy(timedOut = true),
                "waiting for a confirmation" to sample(timedOut = null),
                "done" to TaskReport.of(done, Phase.Done),
                "done, end_not_done" to TaskReport.of(notDone, Phase.Done),
                "idle after the step limit" to
                    TaskReport.of(log(TurnStarted(1), TurnEnded(1, TurnEndReason.LIMIT)), Phase.Idle),
                "stopped by the user" to STOPPED_SAMPLE,
            )
        val all = buildJsonObject { for ((title, report) in cases) put(title, report.toJson()) }
        Golden.assertMatches("mcp/task-report.expected.json", pretty.encodeToString(JsonObject.serializer(), all))
    }

    private fun waitingFor(
        log: SessionLog,
        prompt: String,
    ): TaskReport.Waiting? = TaskReport.of(log, Phase.Waiting(WaitReason.USER, PromptId(prompt))).waitingFor

    private fun completedTurn(
        turn: Int,
        answer: String,
    ): Array<SessionEvent> =
        arrayOf(
            TurnStarted(turn),
            StepStarted(turn, 1),
            AssistantMessage(1, PROVIDER, MODEL, listOf(Part.Text(answer)), StopReason.END_TURN),
            StepEnded(turn, 1, StepOutcome.COMPLETED),
            TurnEnded(turn, TurnEndReason.COMPLETED),
        )

    private companion object {
        const val CREATED = 1_000L
        val PROVIDER = ProviderId("p")
        val MODEL = ModelId("m")
        val CARD = ConfirmCard(ToolCallId("c1"), ConfirmReason.OUTWARD, "发送消息")

        /** The header the loop writes before each main request. */
        val HEADER =
            RequestHeader(
                PROVIDER,
                MODEL,
                ModelProtocol.ANTHROPIC_MESSAGES,
                TEST_WIRE,
                listOf(PromptBlock("identity", "You operate a phone.")),
                emptyList(),
                CacheLayout.NONE,
                ContextEditPolicy.ClientSide,
            )

        /** A log of task `task-7`, created at [CREATED], whose records are written 10 ms apart after it. */
        fun log(vararg events: SessionEvent): SessionLog =
            SessionLog(
                SessionHeader(
                    version = SessionFormat.CURRENT_VERSION,
                    sessionId = SessionId("s1"),
                    taskId = TaskId("task-7"),
                    createdAt = CREATED,
                ),
                events.mapIndexed { index, event -> SessionRecord(index + 1L, CREATED + 10 * (index + 1), event) },
            )

        fun sample(timedOut: Boolean?): TaskReport =
            TaskReport(
                TaskId("task-7"),
                TaskReport.State.WAITING_FOR_USER,
                TaskReport.Waiting.CONFIRM,
                null,
                null,
                null,
                steps = 3,
                requests = 4,
                startedAt = 1_000,
                updatedAt = 2_000,
                timedOut = timedOut,
            )

        val STOPPED_SAMPLE =
            TaskReport(
                TaskId("task-7"),
                TaskReport.State.STOPPED,
                null,
                TaskReport.Stop.USER,
                TurnEndReason.STOPPED,
                null,
                steps = 5,
                requests = 6,
                startedAt = 1_000,
                updatedAt = 3_000,
            )
    }
}

/** A client's own format, writing every default. */
private val WITH_DEFAULTS = Json { encodeDefaults = true }
