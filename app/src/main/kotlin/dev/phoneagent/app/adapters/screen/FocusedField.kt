package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail

/**
 * The text field ENTER and typing without a target go to, held to the one the policy judged them
 * by. Neither names its field: the port takes the one holding input focus
 * ([Aims.focusedEditable]), while the policy judged the action by the focused element of the read
 * it was judged again on ([enteredIn], [typedInto]). The action is made only on that very field.
 */
internal object FocusedField {
    /**
     * The field the policy judges ENTER by on the snapshot of [read] at [detail]: the first focused
     * element it shows, whatever it is, as the ENTER of `ScreenIntents` takes it; `null` when there
     * is none or it is not a text field, so that no field ENTER could go to is the one judged.
     */
    fun enteredIn(
        read: TreeRead,
        detail: SnapshotDetail,
    ): ReadElement? = shown(read, detail).firstOrNull(::focused)?.takeIf(::editable)

    /**
     * The field the policy judges typing without a target by on the snapshot of [read] at
     * [detail]: the first focused text field it shows, which `Fields.typingTarget` types into;
     * `null` when none.
     */
    fun typedInto(
        read: TreeRead,
        detail: SnapshotDetail,
    ): ReadElement? = shown(read, detail).firstOrNull { focused(it) && editable(it) }

    /**
     * Whether [field], about to take ENTER or typing, may: it holds input focus in [now], the
     * display's windows just before the action, and it is [judged], the field the policy judged
     * the action by ([enteredIn], [typedInto]), the same node of the same window. Another field,
     * one that cannot be told to be it, or none judged, is not: focus moved after the read, or the
     * read and the port find focus otherwise.
     */
    fun kept(
        field: AccessibilityNodeInfo,
        now: List<AccessibilityWindowInfo>,
        judged: ReadElement?,
    ): Boolean = field == judged?.node && Aims.focusedEditable(now) == field

    private fun shown(
        read: TreeRead,
        detail: SnapshotDetail,
    ): Sequence<ReadElement> = read.elements.asSequence().filter { detail == SnapshotDetail.FULL || it.brief }

    private fun focused(candidate: ReadElement): Boolean = ElementState.FOCUSED in candidate.element.states

    private fun editable(candidate: ReadElement): Boolean =
        candidate.element.role == ElementRole.INPUT || ElementState.EDITABLE in candidate.element.states
}
