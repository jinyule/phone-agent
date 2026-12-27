package dev.phoneagent.app.task

import dev.phoneagent.core.agent.LoopTexts
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus

private const val HAND_TO_USER = "hand_to_user"
private val SCREEN_LOST: String = ScreenUnavailableException::class.java.name

/** The product runs with the default texts (`ProductConfig.loop`). */
private val SCREEN_UNKNOWN: String = LoopTexts().screenUnknown

/** [this] after a step's [event]: its call, its start, its result, or a screen withheld while it ran. */
internal fun ChatState.stepped(event: SessionEvent): ChatState =
    when {
        event is ToolCallRecorded -> called(event.call)
        event is ToolStarted -> updated(event.callId) { it.copy(started = true) }
        event is ToolResultRecorded -> updated(event.callId) { finished(it, event.result) }
        event is ScreenJudged && event.outcome == JudgmentOutcome.WITHHELD -> withheld(event)
        else -> this
    }

/** [this] with the step of [callId] changed by [change]. */
internal fun ChatState.updated(
    callId: ToolCallId,
    change: (ChatEntry.Step) -> ChatEntry.Step,
): ChatState = copy(entries = entries.map { if (it is ChatEntry.Step && it.callId == callId) change(it) else it })

private fun ChatState.withheld(event: ScreenJudged): ChatState =
    updated(event.callId) { it.copy(withheld = it.withheld + event.snapshot) }

private fun ChatState.called(call: ToolCall): ChatState =
    if (entries.any { it is ChatEntry.Step && it.callId == call.id }) {
        this
    } else {
        said(ChatEntry.Step(call.id, call.name, call, cards.card(call, null, started = false)))
    }

private fun ChatState.finished(
    step: ChatEntry.Step,
    result: ToolResult,
): ChatEntry.Step =
    step.copy(
        card = step.call?.let { cards.card(it, result, step.started) } ?: step.card,
        status = result.status,
        place = placeOf(step, result),
    )

/**
 * Where the app of [step]'s call is after [result], once a hand-off started for the call (by
 * hand_to_user, or by the policy for a call it handed off): a stop (CANCELLED) while that hand-off
 * is open, with no `handoff/end`, leaves the app with the user, whether or not the call itself ran;
 * a stop after it ended changes nothing (one that ended without the app taken back already said
 * so, `handoff/end` NOT_TAKEN_BACK). An ERROR or TIMEOUT of hand_to_user that says the screen is
 * unknown after a lost screen leaves it unknown. Every other result says nothing: the app is on
 * the agent's screen, or was never moved.
 */
private fun ChatState.placeOf(
    step: ChatEntry.Step,
    result: ToolResult,
): AppPlace? {
    val handoffs = handoffCalls.filterValues { it == step.callId }.keys
    return when {
        handoffs.isEmpty() -> step.place
        result.status == ToolStatus.CANCELLED && handoffs.any { it !in endedHandoffs } -> AppPlace.LEFT_WITH_USER
        step.tool == HAND_TO_USER && screenLost(result) -> AppPlace.MAYBE_WITH_USER
        else -> step.place
    }
}

/** Whether [result] is an ERROR or TIMEOUT that says the screen is unknown after a lost screen. */
private fun screenLost(result: ToolResult): Boolean {
    val text = textOf(result.content)
    val failed = result.status == ToolStatus.ERROR || result.status == ToolStatus.TIMEOUT
    return failed && SCREEN_LOST in text && SCREEN_UNKNOWN in text
}
