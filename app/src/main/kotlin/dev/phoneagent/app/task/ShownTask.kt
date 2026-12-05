package dev.phoneagent.app.task

import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The task the chat shows, for its [TaskController]: the task ([session]), its current run
 * ([runtime]), the run a stop was given to ([stopping]) and, while a computer's task holds the
 * slot, that task ([computer]). [watch] shows a run in [view] through a [ChatFollower], which also
 * tells [lost] once the task's agent display is lost; [forget] drops it all.
 *
 * Threading: touched on the controller's thread only, as [scope] runs.
 */
internal class ShownTask(
    private val scope: CoroutineScope,
    private val view: MutableStateFlow<TaskView>,
    private val problem: (TaskProblem) -> Unit,
    private val lost: () -> Unit,
) {
    /** The task, `null` before its first command and once forgotten. */
    var session: TaskSession? = null

    /** Its current run. */
    var runtime: TaskRuntime? = null

    /** The run a stop was given to, which a command waits for. */
    var stopping: TaskRuntime? = null

    /** The computer's task that holds the slot. */
    var computer: TaskId? = null

    private var follower: ChatFollower? = null

    /** Forgets the task: nothing of it reaches the view any more. Waits for nothing and closes nothing. */
    fun forget() {
        follower?.close()
        follower = null
        session = null
        runtime = null
        stopping = null
        computer = null
    }

    /**
     * Makes [next] the current run of [task] and shows it in place of the run before. Returns
     * without waiting for the view's read of the log (it runs in the follower, outside the
     * controller's command lock), so a stop reaches the run and shows while that read still hangs.
     */
    fun watch(
        task: TaskSession,
        next: TaskRuntime,
    ) {
        if (task !== session) follower?.close()
        val following = follower?.takeIf { task === session } ?: ChatFollower(scope, task, view, problem, lost)
        follower = following
        session = task
        runtime = next
        following.follow(next)
    }
}
