package dev.phoneagent.app.adapters.surface

import android.view.Display
import dev.phoneagent.app.helper.HelperCallException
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
 * main display. Those are the ones muted when its task was moved back and the package of the top
 * application window on the display, read by the caller before the hand-out
 * ([HeldDisplay.carried]) if it was read on the task moved (WP14 D PR1 r3 T3); another package of
 * the task is not known and stays among the mutes. Only a failure before the move is a
 * [ScreenUnavailableException]; a helper that does not answer the move, or a refused move after
 * which the agent display's top changed, leaves it unknown whether the app moved (a plain
 * [IOException]).
 *
 * Back: the app goes back and is waited for on top of the agent display
 * ([SurfaceConfig.takeBackWaitMs]). A caller cancelled before the move starts, while it waits for
 * [io] included, moves nothing: the app stays with the user. Only a move the helper refused while
 * the app is still on top of the main display is a [ScreenUnavailableException] (it stays with the
 * user); any other failure leaves it unknown where the app is (a plain [IOException]). A refusal is
 * judged in the move's block, so it counts for a caller cancelled meanwhile too. An app that
 * stays with the user has its packages forgotten as for a dropped hand-out (WP14 D PR1 r2 M7b); one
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
     * id. [shown] is what was read on top there just before; its package goes with the app only if
     * it was read on the task moved, and not when it could not be read.
     */
    suspend fun handOut(
        held: HeldDisplay,
        task: TaskId,
        kind: HandoffKind,
        shown: Shown?,
    ): HandoffTicket {
        val top = asked { held.helper.topTask(held.displayId) }
        if (top == NO_TASK) throw ScreenUnavailableException("no app is open on the agent display")
        // Another task came on top since the read (WP14 D PR1 r3 T3): its package is not known.
        val carried = shown?.takeIf { it.task == top }?.pkg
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
                    committed(held, task, kind, top, carried).also { issued = it }
                }
            delivered = true
            return ticket
        } finally {
            // Handed over, but the ticket did not reach the caller, so nothing will take the app
            // back: the handoff is dropped, the app with the user as if opened there.
            if (issued != null && !delivered) {
                held.handed = null
                held.kept(top)
            }
        }
    }

    private fun committed(
        held: HeldDisplay,
        task: TaskId,
        kind: HandoffKind,
        top: Int,
        shown: String?,
    ): HandoffTicket {
        if (!held.helper.moveTask(top, Display.DEFAULT_DISPLAY)) throw notMoved(held, top)
        held.handed = top
        held.carried = listOfNotNull(shown)
        held.setAll(muted = false)
        return HandoffTicket(task, kind, held.ref, top.toString())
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
                withUser = false
                moved = held.helper.moveTask(task, held.displayId)
                // Judged in the block, so that a caller cancelled meanwhile still has it known where
                // the app is (WP14 D PR1 r3 T2).
                if (!moved) {
                    refused = notBack(held, task).also { withUser = it is ScreenUnavailableException }
                }
            }
            refused?.let { throw it }
            val onTop =
                withTimeoutOrNull(config.takeBackWaitMs) {
                    while (held.helper.topTask(held.displayId) != task) delay(config.pollMs)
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
            if (moved && connected()) held.setAll(muted = true)
            if (withUser) held.kept(task)
        }
    }

    /** Why a move back the helper refused failed: the app stays with the user only if [task] is still on top there. */
    private fun notBack(
        held: HeldDisplay,
        task: Int,
    ): IOException =
        if (held.helper.topTask(Display.DEFAULT_DISPLAY) == task) {
            ScreenUnavailableException("the helper did not move the app back to the agent display")
        } else {
            IOException("the helper refused the move back, but the app is no longer on top of the main display")
        }
}

/**
 * What a hand-out read on top of the agent display before taking the surfaces' lock: Android task
 * [task] as the helper said, then [pkg], the package of the top application window (`null` when it
 * cannot be read).
 */
internal class Shown(
    val task: Int,
    val pkg: String?,
)

/** `topTask` of a display without a task. */
private const val NO_TASK = -1

/** [block], a helper call that settles nothing yet: one the helper does not answer makes the display unavailable. */
internal inline fun <T> asked(block: () -> T): T =
    try {
        block()
    } catch (unanswered: HelperCallException) {
        throw ScreenUnavailableException(unanswered.message.orEmpty(), unanswered)
    }
