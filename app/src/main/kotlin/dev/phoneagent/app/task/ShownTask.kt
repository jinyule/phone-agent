package dev.phoneagent.app.task

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The task the chat shows, for its [TaskController]: the task ([session]), its current run
 * ([runtime]), the run a stop was given to ([stopping]) and, while a computer's task holds the
 * slot, that task ([computer]); for a task the computer follows, that task as it follows it
 * ([tracked]). [watch] shows a run in [view] through a [ChatFollower], which also tells [lost] once
 * the task's agent display is lost; [forget] drops it all.
 *
 * Threading: touched on the controller's thread only, as [scope] runs, but [tracked], which may be
 * read on any thread.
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
    private val following = MutableStateFlow<TrackedTask?>(null)

    /** The task as the computer follows it, `null` for a task of the phone's own. */
    val tracked: StateFlow<TrackedTask?> = following.asStateFlow()

    /** The task is [task] as the computer follows it, from now on until [forget]. */
    fun track(task: TrackedTask) {
        following.value = task
        scope.launch(start = CoroutineStart.UNDISPATCHED) { task.follow(view, tracked) }
    }

    /** The computer finds the task no more ([tracked] is `null`); it stays shown. */
    fun untrack() {
        following.value = null
    }

    /**
     * The server that shared the slot closed: a task the computer started becomes the phone's own
     * ([TaskOrigin.CHAT]) and, when it has work, its run is stopped ([StopCause.SERVER_CLOSED]) and
     * returned; `null` when there was nothing to stop. A current run already being stopped is
     * returned as it is, not stopped again.
     */
    fun serverClosed(): TaskRuntime? {
        val shown = view.value
        if (shown.origin != TaskOrigin.RUN) return null
        view.update { it.copy(origin = TaskOrigin.CHAT) }
        val stoppingNow = stopping?.takeIf { it === runtime && it.phase.value !is Phase.Stopped }
        return stoppingNow ?: runtime?.takeIf { shown.busy }?.also { run ->
            stopping = run
            run.stop(StopCause.SERVER_CLOSED)
        }
    }

    /**
     * Forgets the task: nothing of it reaches the view any more, and the computer finds it no more.
     * Waits for nothing and closes nothing.
     */
    fun forget() {
        follower?.close()
        follower = null
        session = null
        runtime = null
        stopping = null
        computer = null
        following.value = null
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
        val shown = follower?.takeIf { task === session } ?: ChatFollower(scope, task, view, problem, lost)
        follower = shown
        session = task
        runtime = next
        following.value?.ran(next)
        shown.follow(next)
    }
}
