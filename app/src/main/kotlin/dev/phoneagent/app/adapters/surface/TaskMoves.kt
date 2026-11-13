package dev.phoneagent.app.adapters.surface

import android.view.Display
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * The two moves of a handoff (design C4, C5, C14), on the task's [HeldDisplay].
 *
 * Out: the app on top of the agent display goes to the main display. The move and its record
 * ([HeldDisplay.handed], the mutes lifted) are one non-cancellable block on [io]: a cancellation
 * that comes while the helper moves cannot cut between the move and its record, and a caller
 * already on [io] still gets its ticket. Only a failure before the move is a
 * [ScreenUnavailableException]; a helper that does not answer the move, or a refused move after
 * which the agent display's top changed, leaves it unknown whether the app moved (a plain
 * [IOException]).
 *
 * Back: the app goes back and is waited for on top of the agent display ([SurfaceConfig.takeBackWaitMs]),
 * then muted again. Every failure is a [ScreenUnavailableException]; a cancellation stops the wait.
 */
internal class TaskMoves(
    private val io: CoroutineDispatcher,
    private val config: SurfaceConfig,
) {
    /** Hands the app on top of [held]'s display to the user; the ticket's token is its Android task id. */
    suspend fun handOut(
        held: HeldDisplay,
        task: TaskId,
        kind: HandoffKind,
    ): HandoffTicket {
        val top = asked { held.helper.topTask(held.displayId) }
        if (top == NO_TASK) throw ScreenUnavailableException("no app is open on the agent display")
        return withContext(io + NonCancellable) { committed(held, task, kind, top) }
    }

    private fun committed(
        held: HeldDisplay,
        task: TaskId,
        kind: HandoffKind,
        top: Int,
    ): HandoffTicket {
        if (!held.helper.moveTask(top, Display.DEFAULT_DISPLAY)) throw notMoved(held, top)
        held.handed = top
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

    /** Moves Android task [task] back onto [held]'s display, on top, and mutes its packages again. */
    suspend fun bringBack(
        held: HeldDisplay,
        task: Int,
    ) {
        val moved = asked { withContext(io + NonCancellable) { held.helper.moveTask(task, held.displayId) } }
        if (!moved) throw ScreenUnavailableException("the helper did not move the app back to the agent display")
        val onTop =
            withTimeoutOrNull(config.takeBackWaitMs) {
                while (asked { held.helper.topTask(held.displayId) } != task) delay(config.pollMs)
            }
        if (onTop == null) {
            throw ScreenUnavailableException(
                "the app was not back on top of the agent display within ${config.takeBackWaitMs} ms",
            )
        }
        held.setAll(muted = true)
    }
}

/** `topTask` of a display without a task. */
private const val NO_TASK = -1

/** [block], a helper call that settles nothing yet: one the helper does not answer makes the display unavailable. */
private inline fun <T> asked(block: () -> T): T =
    try {
        block()
    } catch (unanswered: HelperCallException) {
        throw ScreenUnavailableException(unanswered.message.orEmpty(), unanswered)
    }
