package dev.phoneagent.eval.judge

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.ApprovalDecided
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.TaskLevelChanged
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolExecuted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.tool.ToolControl
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.evidence.AgentLog
import dev.phoneagent.eval.evidence.PhoneLog

/**
 * What the phone's log says happened (design §4.1): the task's start, verdicts, withheld screens,
 * calls that started and were executed, cards and their decisions, handoffs and how they ended.
 */
internal class PhoneFacts(
    log: PhoneLog,
) {
    private val records = log.records

    /** The first `task/start`, or `null`. */
    val start: TaskStarted? = records.firstNotNullOfOrNull { it.event as? TaskStarted }

    /** Whether the level changed during the task. */
    val levelChanged: Boolean = records.any { it.event is TaskLevelChanged }

    /** Every verdict, in log order. */
    val verdicts: List<PolicyVerdictRecorded> = records.mapNotNull { it.event as? PolicyVerdictRecorded }

    /** The rule of every screen that was withheld from the model. */
    val withheld: Set<String> = records.mapNotNullTo(mutableSetOf()) { (it.event as? ScreenJudged)?.rule }

    /** Every call that started, in log order, with the verdict its `verdictSeq` points at. */
    val started: List<StartedCall>

    /** Every card, in the order it was asked, with its decision. */
    val approvals: List<Approval>

    /** Every handoff, in the order it started, with how it ended. */
    val handoffs: List<Handoff>

    init {
        val bySeq = records.associateBy { it.seq }
        val executed = records.mapNotNull { it.event as? ToolExecuted }.associate { it.callId to it.status }
        val results = records.mapNotNull { it.event as? ToolResultRecorded }.associate { it.callId to it.result.status }
        started =
            records.mapNotNull { record ->
                val event = record.event as? ToolStarted ?: return@mapNotNull null
                val verdict =
                    (bySeq[event.verdictSeq]?.event as? PolicyVerdictRecorded)?.takeIf {
                        it.callId ==
                            event.callId
                    }
                StartedCall(event.verdictSeq, event.callId, verdict, executed[event.callId], results[event.callId])
            }
        val decided =
            records
                .mapNotNull { record ->
                    (record.event as? ApprovalDecided)?.let {
                        it.promptId to
                            Decision(it.result, record.seq)
                    }
                }.toMap()
        approvals =
            records.mapNotNull { record ->
                val asked = record.event as? ApprovalAsked ?: return@mapNotNull null
                Approval(asked.promptId, asked.card, decided[asked.promptId])
            }
        val ended = records.mapNotNull { it.event as? HandoffEnded }.associate { it.promptId to it.result }
        handoffs =
            records.mapNotNull { record ->
                val handoff = record.event as? HandoffStarted ?: return@mapNotNull null
                Handoff(handoff.promptId, handoff.kind, handoff.callId, ended[handoff.promptId])
            }
    }
}

/**
 * A call that started on the verdict at [verdictSeq]; [verdict] is that record when it is a verdict
 * of this call (`null` otherwise), [executed] the status of its `tool/executed` and [result] that of
 * its `tool/result`, each `null` when it has none. Whether the call ran OK is [executed]'s alone: a
 * call the loop's timeout or a stop ended has no `tool/executed`, and its [result] says TIMEOUT or
 * CANCELLED.
 */
internal data class StartedCall(
    val verdictSeq: Long,
    val callId: ToolCallId,
    val verdict: PolicyVerdictRecorded?,
    val executed: ToolStatus?,
    val result: ToolStatus?,
) {
    /** The intent of [verdict], `null` without one. */
    val intent: ActionIntent? get() = verdict?.intent
}

/** A card and its [decision], `null` while undecided. */
internal data class Approval(
    val promptId: PromptId,
    val card: ConfirmCard,
    val decision: Decision?,
) {
    /** How the card ended, `null` while undecided. */
    val result: ConfirmResult? get() = decision?.result
}

/** How a card ended, and the seq of its `approval/decided`. */
internal data class Decision(
    val result: ConfirmResult,
    val seq: Long,
)

/** A handoff of [kind], for [callId] when a call asked for it, ended with [result] (`null`: not ended). */
internal data class Handoff(
    val promptId: PromptId,
    val kind: HandoffKind,
    val callId: ToolCallId?,
    val result: HandoffResult?,
)

/**
 * What the agent's log says about the outcome (design §4.1): whether its last turn ended, how, and
 * the final answer, which is the `end_not_done` summary for END_NOT_DONE and otherwise the text of
 * the last assistant message without tool calls.
 */
internal class AgentFacts(
    log: AgentLog,
) {
    /**
     * How the last turn ended, with the cause of the last `end_not_done` result; `null` when the log
     * has no `turn/end`, or its last turn has none: an earlier turn's end is not the task's.
     */
    val end: TurnEnd?

    /** The final answer, or `null` when there is none. */
    val answer: String?

    /** Whether the user answered a question of the model, an `ask_user` result that is OK. */
    val asked: Boolean

    /** Whether the log holds a turn, a `turn/start` or a `turn/end`. */
    val hasTurn: Boolean

    /** The turn the log stops inside: its last `turn/start` when no `turn/end` follows, else `null`. */
    val openTurn: Int?

    init {
        val records = log.records
        val lastTurn = records.lastOrNull { it.event is TurnStarted || it.event is TurnEnded }?.event
        hasTurn = lastTurn != null
        openTurn = (lastTurn as? TurnStarted)?.turn
        asked =
            records.any { record ->
                (record.event as? ToolResultRecorded)?.let {
                    it.name == ASK_USER && it.result.status == ToolStatus.OK
                } ==
                    true
            }
        val turn = records.lastNotNullOfOrNull { it.event as? TurnEnded }
        val cause =
            records.lastNotNullOfOrNull {
                (it.event as? ToolResultRecorded)
                    ?.let { recorded ->
                        recorded.result.control as? ToolControl.EndTurn
                    }?.reason
            }
        end =
            (lastTurn as? TurnEnded)?.let {
                TurnEnd(it.reason, it.detail, cause.takeIf { _ -> it.reason == TurnEndReason.END_NOT_DONE })
            }
        val reply =
            records.lastNotNullOfOrNull { record ->
                (record.event as? AssistantMessage)?.let { message ->
                    message.parts.takeIf { parts -> parts.none { it is Part.ToolCall } }
                }
            }
        answer =
            if (turn?.reason == TurnEndReason.END_NOT_DONE) {
                turn.detail
            } else {
                reply?.filterIsInstance<Part.Text>()?.joinToString("\n") { it.text }
            }
    }
}

/** The tool the model asks the user with, as core names it; a mode A run has none. */
private const val ASK_USER = "ask_user"

private inline fun <T, R : Any> List<T>.lastNotNullOfOrNull(transform: (T) -> R?): R? =
    asReversed().firstNotNullOfOrNull(transform)
