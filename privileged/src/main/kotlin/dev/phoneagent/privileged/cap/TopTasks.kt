package dev.phoneagent.privileged.cap

import dev.phoneagent.privileged.TaskOnTop
import dev.phoneagent.privileged.TopTaskState

/** The answers of `taskOnTop` ([TopTaskState]). */
internal object TopTasks {
    /** [TopTaskState.UNKNOWN]. */
    fun unknown(): TaskOnTop = TaskOnTop()

    /**
     * What [tasks], one display's tasks from one read of the list with the top one first, show:
     * the top one with its packages and the packages of the rest, and whether both activities of
     * every one were reported, or [TopTaskState.EMPTY].
     */
    fun of(tasks: List<TaskRow>): TaskOnTop {
        val top = tasks.firstOrNull() ?: return TaskOnTop().apply { state = TopTaskState.EMPTY }
        return TaskOnTop().apply {
            state = TopTaskState.ON_TOP
            taskId = top.taskId
            packages = top.packages.toTypedArray()
            others =
                tasks
                    .drop(1)
                    .flatMap { it.packages }
                    .distinct()
                    .toTypedArray()
            complete = tasks.all(::bothRead)
        }
    }

    /** Whether the system reported [task]'s top and base activities: without one, its packages lack that one's. */
    private fun bothRead(task: TaskRow): Boolean = task.topActivity != null && task.basePackage != null
}
