package dev.phoneagent.app.task

import dev.phoneagent.core.ids.TaskId

/** The phone's one task slot, as a computer's task takes it. */
internal fun interface TaskSlot {
    /**
     * Takes the slot for the computer's task [task], shown as [shown], unless a task of the
     * phone's own holds it: `true` when taken. Answers at once and never waits for the slot, since
     * it is asked while the computer's tasks hold their lock.
     */
    suspend fun claimForClient(
        task: TaskId,
        shown: TaskSession,
    ): Boolean
}
