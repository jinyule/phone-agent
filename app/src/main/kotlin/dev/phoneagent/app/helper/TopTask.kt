package dev.phoneagent.app.helper

import dev.phoneagent.privileged.TaskOnTop
import dev.phoneagent.privileged.TopTaskState

/** What `taskOnTop` answered for one of the helper's displays ([TopTaskState]). */
internal sealed interface TopTask {
    /**
     * Android task [taskId] is on top; [packages] are its base and top activities' packages (not
     * those of pages between them), [others] those of the display's other tasks, all from one read
     * of the task list. [complete] is false when the system did not report the base or the top
     * activity of one of the display's tasks: a package of that task is then in neither.
     */
    data class On(
        val taskId: Int,
        val packages: List<String>,
        val others: Set<String>,
        val complete: Boolean,
    ) : TopTask

    /** The display has no task. */
    data object Empty : TopTask

    /** The helper cannot tell: the task list could not be read, or the display is not the app's. */
    data object Unknown : TopTask

    companion object {
        /**
         * [reply] read; `null` when it is not as the helper gives it: a state it does not know, or
         * a task on top without an id or with a package list missing or holding a null.
         */
        fun of(reply: TaskOnTop): TopTask? =
            when (reply.state) {
                TopTaskState.UNKNOWN -> Unknown
                TopTaskState.EMPTY -> Empty
                TopTaskState.ON_TOP -> on(reply)
                else -> null
            }

        private fun on(reply: TaskOnTop): On? {
            val packages = reply.packages?.takeIf { all -> all.none { it == null } }
            val others = reply.others?.takeIf { all -> all.none { it == null } }
            if (reply.taskId < 0 || packages == null || others == null) return null
            return On(reply.taskId, packages.toList(), others.toSet(), reply.complete)
        }
    }
}
