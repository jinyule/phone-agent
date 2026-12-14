package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.session.PolicyRejudged
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionRecord

/**
 * A screen read from the device, kept in full by the record at [seq], which [source] names, read
 * for the call [callId] (`null` for the read after a resume, which belongs to no call).
 */
data class ScreenRead(
    val seq: Long,
    val callId: ToolCallId?,
    val source: String,
    val screen: ScreenSnapshot,
)

/**
 * The screens a log keeps in full, gone through the one way by the privacy checklist
 * ([PrivacyChecklist]) and by a live import ([LiveLogSource.refusals]).
 */
object ScreenReads {
    /**
     * Every screen read from the device in [records], in log order: observed (`screen/snapshot`),
     * read back after an action or a launch (the `after` of `screen/action`, `screen/launch`), and
     * the port's read an action was judged on again before it was made (`policy/rejudged`).
     */
    fun of(records: List<SessionRecord>): List<ScreenRead> =
        records.mapNotNull { record ->
            when (val event = record.event) {
                is ScreenObserved -> {
                    ScreenRead(
                        record.seq,
                        event.callId,
                        "screen/snapshot of ${event.callId?.value ?: "no call"}",
                        event.snapshot,
                    )
                }

                is ScreenActed -> {
                    event.outcome.after?.let {
                        ScreenRead(
                            record.seq,
                            event.callId,
                            "screen/action of ${event.callId.value}",
                            it,
                        )
                    }
                }

                is ScreenLaunched -> {
                    event.outcome.after?.let {
                        ScreenRead(
                            record.seq,
                            event.callId,
                            "screen/launch of ${event.callId.value}",
                            it,
                        )
                    }
                }

                is PolicyRejudged -> {
                    ScreenRead(record.seq, event.callId, "policy/rejudged of ${event.callId.value}", event.snapshot)
                }

                else -> {
                    null
                }
            }
        }

    /** The screens of [records] a `screen/judged` names, whatever it decided. */
    fun judged(records: List<SessionRecord>): Set<SnapshotId> =
        records.mapNotNullTo(HashSet()) { (it.event as? ScreenJudged)?.snapshot }

    /**
     * The reads of [records] that no `screen/judged` names ([judged]): the model never saw them,
     * and the log does not say whether it may have. They are the screens the runtime reads itself
     * (S' of the re-check after an approval, the read after a hand-off or a resume, the port's read
     * an action was judged on again) and a tool's read cut off before its judgment.
     */
    fun unjudged(records: List<SessionRecord>): List<ScreenRead> {
        val judged = judged(records)
        return of(records).filter { it.screen.id !in judged }
    }
}
