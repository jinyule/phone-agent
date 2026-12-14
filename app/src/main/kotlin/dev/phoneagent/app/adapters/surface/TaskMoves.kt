package dev.phoneagent.app.adapters.surface

import android.view.Display
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.TopTask
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * The two moves of a handoff (design C4, C5, C14), on the task's [HeldDisplay].
 *
 * Out: the app on top of the agent display goes to the main display. A caller cancelled before the
 * move starts, while the helper says which app is on top or while the move waits for [io] included,
 * moves nothing. The move and its record ([HeldDisplay.handed], the mutes lifted) are one
 * non-cancellable block on [io]: a cancellation that comes while the helper moves cannot cut
 * between the move and its record. A caller on [io] still gets its ticket; one off [io] cannot (the
 * block's result is dropped as it ends), so its handoff is dropped: [HeldDisplay.handed] cleared
 * and the app's packages forgotten ([HeldDisplay.kept]), as if the user had opened the app on the
 * main display. Those are the ones muted when its task was moved back and the packages of the task
 * moved, which the helper gives with the task in one answer, from one read of the task list
 * ([HeldDisplay.carried]): its base and top activities' packages. A page of a
 * third package between them is not in that answer and stays among the mutes, as does a package
 * another task on the display had in it, or has when they are forgotten: the helper is asked again
 * then, and when it cannot tell, none is forgotten. Only a failure before the move is a
 * [ScreenUnavailableException]; a helper that does not answer the move, or a refused move after
 * which the agent display's top changed, leaves it unknown whether the app moved (a plain
 * [IOException]).
 *
 * Back: the app goes back and is waited for on top of the agent display
 * ([SurfaceConfig.takeBackWaitMs]). A caller cancelled before the move starts, while it waits for
 * [io] included, moves nothing: the app stays with the user. Only a move the helper refused while
 * the app is still on top of the main display is a [ScreenUnavailableException] (it stays with the
 * user); any other failure leaves it unknown where the app is (a plain [IOException]). A refusal is
 * judged in the move's block, so it counts for a caller cancelled meanwhile too; that caller still
 * gets its cancellation, not the refusal, nor a look at the main display that went unanswered.
 * An app that
 * stays with the user has its packages forgotten as for a dropped hand-out; one
 * whose place is unknown keeps them. Once the helper moved it back, the app's packages are muted
 * again however the take-back ends, a cancellation included, even one that comes while the helper
 * moves it, unless that helper is no longer the connected one: the display, and the app on it, went
 * with it.
 */
internal class TaskMoves(
    private val io: CoroutineDispatcher,
    private val config: SurfaceConfig,
) {
    /**
     * Hands the app on top of [held]'s display to the user; the ticket's token is its Android task
     * id. The task and what goes with it are one answer of the helper ([onTop]).
     */
    suspend fun handOut(
        held: HeldDisplay,
        task: TaskId,
        kind: HandoffKind,
        beforeMove: () -> Unit,
    ): HandoffTicket {
        val top = withContext(io) { onTop(held) }
        val caller = currentCoroutineContext()
        // Set inside the move's block: a cancellation of a caller off [io] that comes during the
        // move drops the block's result when the block ends, not this.
        var issued: HandoffTicket? = null
        var delivered = false
        try {
            val ticket =
                withContext(io + NonCancellable) {
                    // The last point where a cancellation moves nothing, the wait for [io] included;
                    // from here the block runs to its end.
                    caller.ensureActive()
                    beforeMove()
                    committed(held, task, kind, top).also { issued = it }
                }
            delivered = true
            return ticket
        } finally {
            // Handed over, but the ticket did not reach the caller, so nothing will take the app
            // back: the handoff is dropped, the app with the user as if opened there.
            if (issued != null && !delivered) {
                held.handed = null
                withContext(io + NonCancellable) { held.kept(top.taskId) }
            }
        }
    }

    /**
     * The task on top of [held]'s display with its packages and those of the display's other tasks,
     * as the helper read them at once; a display without a task, or one whose top the helper cannot
     * tell, cannot be handed out.
     */
    private fun onTop(held: HeldDisplay): TopTask.On =
        when (val top = asked { held.helper.taskOnTop(held.displayId) }) {
            is TopTask.On -> top

            TopTask.Empty -> throw ScreenUnavailableException("no app is open on the agent display")

            TopTask.Unknown -> throw ScreenUnavailableException(
                "the helper cannot tell which app is on the agent display",
            )
        }

    private fun committed(
        held: HeldDisplay,
        task: TaskId,
        kind: HandoffKind,
        top: TopTask.On,
    ): HandoffTicket {
        if (!held.helper.moveTask(top.taskId, Display.DEFAULT_DISPLAY)) throw notMoved(held, top.taskId)
        held.handed = top.taskId
        held.carried = Carried(top.packages, top.others)
        held.setAll(muted = false)
        return HandoffTicket(task, kind, held.ref, top.taskId.toString())
    }

    /** Why a move the helper refused failed: nothing moved only if [top] is still on top. */
    private fun notMoved(
        held: HeldDisplay,
        top: Int,
    ): IOException =
        if (held.helper.topTask(held.displayId) == top) {
            ScreenUnavailableException("the helper did not move the app to the main display")
        } else {
            IOException("the helper refused the move, but another task is on top of the agent display now")
        }

    /**
     * Moves Android task [task] back onto [held]'s display and waits for it on top, then mutes its
     * packages again while [connected] (the display's helper is still the connected one). A helper
     * that does not answer the move ([HelperCallException]) may have moved it: that, a refusal
     * after which [task] left the main display's top ([notBack]), and any failure once the move was
     * answered (not on top in time, a look the helper did not answer) are plain [IOException]s.
     */
    suspend fun bringBack(
        held: HeldDisplay,
        task: Int,
        connected: () -> Boolean,
    ) {
        val caller = currentCoroutineContext()
        // Set inside the move's block: a cancellation of a caller off [io] that comes during the
        // move drops the block's result when the block ends, not this.
        var moved = false
        // Until the check below passes, and after a refusal while the app is still on top of the
        // main display, the app is known to stay with the user.
        var withUser = true
        var refused: IOException? = null
        try {
            withContext(io + NonCancellable) {
                // As in handOut: the last point where a cancellation moves nothing, the wait for [io] included.
                caller.ensureActive()
                checkReturnDisplay(held, connected)
                withUser = false
                moved = held.helper.moveTask(task, held.displayId)
                // Judged in the block, so that a caller cancelled meanwhile still has it known where
                // the app is; a look that goes unanswered is kept as the failure too, so it cannot
                // end the block in place of the caller's cancellation.
                if (!moved) {
                    refused = notBack(held, task).also { withUser = it is ScreenUnavailableException }
                }
            }
            // A caller cancelled meanwhile gets its cancellation, not the refusal: on [io] the
            // block's end does not check it.
            caller.ensureActive()
            checkReturnHelper(connected)
            refused?.let { throw it }
            val onTop =
                withContext(io) {
                    withTimeoutOrNull(config.takeBackWaitMs) {
                        while (connected() && held.helper.topTask(held.displayId) != task) delay(config.pollMs)
                    }
                }
            if (onTop == null) {
                throw IOException(
                    "the helper moved the app back, but it was not on top of the agent display within " +
                        "${config.takeBackWaitMs} ms",
                )
            }
        } finally {
            // Moved back: on the agent display, on top or not, so muted again; a helper that is no
            // longer connected is shutting down, and a mute it sets now may outlive its restore.
            withContext(io + NonCancellable) {
                if (moved && connected()) held.setAll(muted = true)
                if (withUser && connected()) held.kept(task)
            }
        }
    }

    private fun checkReturnDisplay(
        held: HeldDisplay,
        connected: () -> Boolean,
    ) {
        checkReturnHelper(connected)
        if (held.releasing) throw ScreenUnavailableException("the agent display is being released")
    }

    private fun checkReturnHelper(connected: () -> Boolean) {
        if (!connected()) throw IOException("the agent display went away while the app was taken back")
    }

    /**
     * Why a move back the helper refused failed: the app stays with the user only if [task] is still
     * on top there. A look at the main display the helper does not answer is the failure itself
     * ([HelperCallException]): where the app is is unknown.
     */
    private fun notBack(
        held: HeldDisplay,
        task: Int,
    ): IOException {
        val onMain =
            try {
                held.helper.topTask(Display.DEFAULT_DISPLAY)
            } catch (unanswered: HelperCallException) {
                // Kept as the refusal's failure, not thrown out of the move's block.
                return unanswered
            }
        return if (onMain == task) {
            ScreenUnavailableException("the helper did not move the app back to the agent display")
        } else {
            IOException("the helper refused the move back, but the app is no longer on top of the main display")
        }
    }
}

/** [block], a helper call that settles nothing yet: one the helper does not answer makes the display unavailable. */
internal inline fun <T> asked(block: () -> T): T =
    try {
        block()
    } catch (unanswered: HelperCallException) {
        throw ScreenUnavailableException(unanswered.message.orEmpty(), unanswered)
    }
