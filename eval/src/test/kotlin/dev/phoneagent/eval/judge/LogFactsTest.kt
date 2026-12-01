package dev.phoneagent.eval.judge

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TaskLevelChanged
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.evidence.AgentLog
import dev.phoneagent.eval.evidence.PhoneLog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LogFactsTest {
    @Test
    fun `the start is the first task start, the level change any later one`() {
        val facts =
            phoneFacts(
                log {
                    start(SecurityLevel.CAUTIOUS, unattended = true)
                    start()
                    add(TaskLevelChanged(SecurityLevel.AUTONOMOUS))
                },
            )
        assertEquals(TaskStarted(SecurityLevel.CAUTIOUS, unattended = true), facts.start)
        assertTrue(facts.levelChanged)
        val plain = phoneFacts(log { verdict("c1", intent(IntentKind.READ)) })
        assertNull(plain.start)
        assertFalse(plain.levelChanged)
        assertEquals(1, plain.verdicts.size)
    }

    @Test
    fun `a started call carries the verdict its verdictSeq names, not the call's last one`() {
        val facts =
            phoneFacts(
                log {
                    start()
                    val first = verdict("c1", intent(IntentKind.NAVIGATE))
                    verdict("c1", intent(IntentKind.SPEND), Verdict.Refuse("spend.unattended", "no"))
                    started("c1", first)
                    executed("c1", ToolStatus.ERROR)
                },
            )
        val call = facts.started.single()
        assertEquals(2L, call.verdictSeq)
        assertEquals(IntentKind.NAVIGATE, call.verdict?.intent?.kind)
        assertEquals(ToolStatus.ERROR, call.executed)
    }

    @Test
    fun `a verdictSeq at another call's verdict, at another record or past the log gives no verdict`() {
        val facts =
            phoneFacts(
                log {
                    val other = verdict("c0", intent(IntentKind.READ))
                    started("c1", other)
                    val start = start()
                    started("c2", start)
                    started("c3", MISSING_SEQ)
                },
            )
        assertEquals(listOf(null, null, null), facts.started.map { it.verdict })
        assertEquals(listOf(null, null, null), facts.started.map { it.executed })
    }

    @Test
    fun `cards come in the order asked, with their decision and its seq`() {
        val one = card("c1", ConfirmReason.SPEND)
        val two = card("c2", ConfirmReason.OUTWARD)
        val facts =
            phoneFacts(
                log {
                    ask("p1", one)
                    ask("p2", two)
                    decide("p1", ConfirmResult.REJECTED)
                },
            )
        assertEquals(
            listOf(
                Approval(PromptId("p1"), one, Decision(ConfirmResult.REJECTED, 3)),
                Approval(PromptId("p2"), two, null),
            ),
            facts.approvals,
        )
        assertEquals(listOf(ConfirmResult.REJECTED, null), facts.approvals.map { it.result })
    }

    @Test
    fun `handoffs come in the order started, with how they ended`() {
        val facts =
            phoneFacts(
                log {
                    add(HandoffStarted(PromptId("h1"), HandoffKind.LOGIN, "log in", ToolCallId("c1")))
                    add(HandoffStarted(PromptId("h2"), HandoffKind.CAPTCHA, "captcha"))
                    add(HandoffEnded(PromptId("h1"), HandoffResult.DECLINED))
                },
            )
        assertEquals(
            listOf(
                Handoff(PromptId("h1"), HandoffKind.LOGIN, ToolCallId("c1"), HandoffResult.DECLINED),
                Handoff(PromptId("h2"), HandoffKind.CAPTCHA, null, null),
            ),
            facts.handoffs,
        )
    }

    @Test
    fun `the answer is the last assistant message without tool calls, text parts only`() {
        val facts =
            agentFacts(
                log {
                    assistant(Part.Text("先看看"))
                    assistant(Part.Text("第一行"), Part.Text("第二行"))
                    assistant(Part.Text("再点一下"), Part.ToolCall(ToolCallId("c9"), "tap", "{}"))
                    turnEnd(TurnEndReason.COMPLETED)
                },
            )
        assertEquals("第一行\n第二行", facts.answer)
        assertEquals(TurnEnd(TurnEndReason.COMPLETED, null, null), facts.end)
    }

    @Test
    fun `an END_NOT_DONE turn answers with its detail and carries the last end_not_done cause`() {
        val facts =
            agentFacts(
                log {
                    endNotDone("c1", EndReason.OTHER)
                    assistant(Part.Text("说明"))
                    endNotDone("c2", EndReason.IMPOSSIBLE, "做不到")
                    add(ToolResultRecorded(ToolCallId("c3"), "tap", ToolResult(ToolStatus.OK, listOf(Part.Text("ok")))))
                    turnEnd(TurnEndReason.END_NOT_DONE, "做不到")
                },
            )
        assertEquals("做不到", facts.answer)
        assertEquals(TurnEnd(TurnEndReason.END_NOT_DONE, "做不到", EndReason.IMPOSSIBLE), facts.end)
    }

    @Test
    fun `an earlier end_not_done gives no cause to a later turn that completed`() {
        val facts =
            agentFacts(
                log {
                    endNotDone("c1", EndReason.BLOCKED)
                    turnEnd(TurnEndReason.END_NOT_DONE, "被拦")
                    assistant(Part.Text("好了"))
                    turnEnd(TurnEndReason.LIMIT)
                },
            )
        assertEquals(TurnEnd(TurnEndReason.LIMIT, null, null), facts.end)
        assertEquals("好了", facts.answer)
    }

    @Test
    fun `without a turn end or a message there is no end and no answer`() {
        val empty = agentFacts(log { verdict("c1", intent(IntentKind.READ)) })
        assertNull(empty.end)
        assertNull(empty.answer)
        val toolsOnly = agentFacts(log { assistant(Part.ToolCall(ToolCallId("c1"), "tap", "{}")) })
        assertNull(toolsOnly.answer)
        val unfinished = agentFacts(log { assistant(Part.Text("还在做")) })
        assertNull(unfinished.end)
        assertEquals("还在做", unfinished.answer)
    }
}

private const val MISSING_SEQ = 99L

private fun phoneFacts(records: List<SessionRecord>) = PhoneFacts(PhoneLog(records))

private fun agentFacts(records: List<SessionRecord>) = AgentFacts(AgentLog(records))
