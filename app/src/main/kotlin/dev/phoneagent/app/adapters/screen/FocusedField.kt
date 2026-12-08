package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail

/**
 * The text field ENTER and typing without a target go to, held to the one the policy judged them
 * by. Neither names its field: the port takes the one holding input focus
 * ([Aims.focusedEditable]), while the policy judged the action by the focused field of the read
 * it was judged again on ([judgedOn]). The action is made only on that very field.
 */
internal object FocusedField {
    /**
     * The field the policy takes for the focused one on the snapshot of [read] at [detail]: the
     * first focused text field it shows, which `Fields.typingTarget` types into and the ENTER of
     * `ScreenIntents` submits when no other focused element comes before it; `null` when none.
     */
    fun judgedOn(
        read: TreeRead,
        detail: SnapshotDetail,
    ): ReadElement? =
        read.elements.firstOrNull { candidate ->
            val element = candidate.element
            (detail == SnapshotDetail.FULL || candidate.brief) &&
                ElementState.FOCUSED in element.states &&
                (element.role == ElementRole.INPUT || ElementState.EDITABLE in element.states)
        }

    /**
     * Whether [field], about to take ENTER or typing, may: it holds input focus in [now], the
     * display's windows just before the action, and it is the field the policy judged the action
     * by on [read] at [detail] ([judgedOn]), the same node of the same window. Without a field
     * nothing reaches the device, and nothing is held. Another field, or one that cannot be told to
     * be it, is not: focus moved after the read, or the read and the port find focus otherwise.
     */
    fun kept(
        field: AccessibilityNodeInfo?,
        now: List<AccessibilityWindowInfo>,
        read: TreeRead,
        detail: SnapshotDetail,
    ): Boolean = field == null || (Aims.focusedEditable(now) == field && field == judgedOn(read, detail)?.node)
}
