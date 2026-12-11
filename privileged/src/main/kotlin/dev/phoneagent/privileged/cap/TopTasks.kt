package dev.phoneagent.privileged.cap

import dev.phoneagent.privileged.TaskOnTop
import dev.phoneagent.privileged.TopTaskState

/** The answers of `taskOnTop` ([TopTaskState]). */
internal object TopTasks {
    /** [TopTaskState.UNKNOWN]. */
    fun unknown(): TaskOnTop = TaskOnTop()

    /**
     * What [read], one display's tasks from one read of the list with the top one first, shows:
     * the top one with its packages and the packages of the rest, and whether the answer is
     * complete, or [TopTaskState.EMPTY]. It is complete when the read was not cut and both
     * activities of every task were reported. A cut read may have left out tasks of the display,
     * though not its top one unless [MAX_TASKS] tasks or more are visible: the system lists the
     * visible tasks first, and a display's top task is visible. That takes as given that the
     * display's first row is its top task and that the task is requested visible, which the order
     * does not promise for a top task that is hidden or in a transition. Without any of the
     * display's tasks, which one is on top is not known ([unknown]).
     */
    fun of(read: TaskRead): TaskOnTop {
        val tasks = read.rows
        val top =
            tasks.firstOrNull()
                ?: return if (read.cut) unknown() else TaskOnTop().apply { state = TopTaskState.EMPTY }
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
            complete = !read.cut && tasks.all(::bothRead)
        }
    }

    /** Whether the system reported [task]'s top and base activities: without one, its packages lack that one's. */
    private fun bothRead(task: TaskRow): Boolean = task.topActivity != null && task.basePackage != null
}
