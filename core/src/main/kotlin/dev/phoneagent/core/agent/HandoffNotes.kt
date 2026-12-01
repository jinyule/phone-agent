package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffMoved
import dev.phoneagent.core.session.HandoffPlace
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.SessionRecord

/**
 * Where the app is after call [callId]'s handoff, when the call's last `handoff/end` is
 * NOT_TAKEN_BACK (the take-back after the user's turn failed): [LoopTexts.leftWithUser] when that
 * prompt's last `handoff/moved` is USER (the port threw ScreenUnavailableException: the app stayed
 * on the main display), else [LoopTexts.placeUnknown]. `null` when the call's last handoff ended
 * otherwise, or it had none. Read from the log alone, when the call's result is made.
 */
internal fun notTakenBackNote(
    records: List<SessionRecord>,
    callId: ToolCallId,
    texts: LoopTexts,
): String? {
    val events = records.map(SessionRecord::event)
    val prompts =
        events
            .filterIsInstance<HandoffStarted>()
            .filter { it.callId == callId }
            .mapTo(HashSet()) { it.promptId }
    val end = events.filterIsInstance<HandoffEnded>().lastOrNull { it.promptId in prompts }
    if (end?.result != HandoffResult.NOT_TAKEN_BACK) return null
    val last = events.filterIsInstance<HandoffMoved>().lastOrNull { it.promptId == end.promptId }
    return if (last?.to == HandoffPlace.USER) texts.leftWithUser else texts.placeUnknown
}
