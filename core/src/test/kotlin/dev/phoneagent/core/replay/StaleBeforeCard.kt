package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import kotlinx.serialization.json.JsonPrimitive

/**
 * A call the runtime answered, just before showing a card for it, with the stale outcome the
 * screen port foresaw (`ScreenPort.staleBeforeCheck`): the port's answer is not logged, so replay
 * gives it again from what is. It was asked once before each card the call showed ([cardsBefore]
 * of them, each asked of a port that answered none) and then answered [reason].
 */
data class StaleBeforeCard(
    val cardsBefore: Int,
    val reason: StaleReason,
)

/**
 * The calls of [records] answered before a card with a stale outcome, a pure function of the log:
 * a call whose result says a stale reason (`details.staleReason`) and that has no `tool/started`.
 * Only that answer gives such a result without the call having run; a call that ran and was
 * answered stale by its action has its `tool/started`, and one refused (unattended, rejected,
 * expired) or stopped while its card was shown has a result without a stale reason, or none.
 * [StaleBeforeCard.cardsBefore] counts the call's `approval/asked`.
 */
fun staleBeforeCards(records: List<SessionRecord>): Map<ToolCallId, StaleBeforeCard> {
    val cards = HashMap<ToolCallId, Int>()
    val started = HashSet<ToolCallId>()
    val stale = LinkedHashMap<ToolCallId, StaleBeforeCard>()
    for (record in records) {
        val event = record.event
        if (event is ApprovalAsked) cards.merge(event.card.callId, 1, Int::plus)
        if (event is ToolStarted) started += event.callId
        if (event is ToolResultRecorded) {
            val reason = (event.result.details?.get(STALE_REASON) as? JsonPrimitive)?.content
            if (reason != null && event.callId !in started) {
                stale[event.callId] = StaleBeforeCard(cards[event.callId] ?: 0, StaleReason.valueOf(reason))
            }
        }
    }
    return stale
}

/** The key a tool result names its stale reason by (`ToolResults`). */
private const val STALE_REASON = "staleReason"

/**
 * The device side of a log that holds all of it (no `replay.override.json`): its port calls by call
 * ([DeviceScript.of]) and the calls answered stale before a card ([staleBeforeCards]).
 */
class LoggedDevice(
    val steps: Map<ToolCallId?, List<DeviceStep>>,
    val staleBeforeCards: Map<ToolCallId, StaleBeforeCard>,
) {
    companion object {
        /** The device side of [records]. */
        fun of(records: List<SessionRecord>): LoggedDevice =
            LoggedDevice(DeviceScript.of(records, ReplayOverride()), staleBeforeCards(records))
    }
}
