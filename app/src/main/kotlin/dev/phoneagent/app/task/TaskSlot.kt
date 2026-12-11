package dev.phoneagent.app.task

import dev.phoneagent.core.ids.TaskId

/** The phone's one task slot, as a computer's task takes it. */
internal fun interface TaskSlot {
    /**
     * Takes the slot for the computer's task [task], shown as [shown], unless a task of the
     * phone's own holds it, or the user on the phone paused the computer or asked to: `true` when
     * taken. Answers at once and never waits for the slot, since it is asked while the computer's
     * tasks hold their lock.
     */
    suspend fun claimForClient(
        task: TaskId,
        shown: TaskSession,
    ): Boolean

    /**
     * The computer's task [task], which took the slot ([claimForClient]), did not open: the slot
     * is given back, unless another task took it meanwhile. Never waits for the slot, for the same
     * reason; the slot may be given back after this returns. Does nothing by default.
     */
    fun withdraw(task: TaskId) {
        // Nothing taken.
    }
}
