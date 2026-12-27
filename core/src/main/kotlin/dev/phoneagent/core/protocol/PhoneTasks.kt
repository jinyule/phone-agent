package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionLog
import kotlinx.coroutines.flow.StateFlow

/**
 * The phone's tasks as the task-level tools reach them: the app's one task slot.
 * Implemented by the app over its task controller; core only calls it.
 */
public interface PhoneTasks {
    /**
     * `task_run`: starts a task with [request] in the slot, with the phone's main model and
     * security level, unattended when [TaskRunRequest.unattended] is or the server refuses what
     * needs confirming, at most [TaskRunRequest.maxSteps] steps a turn when that is below the
     * app's own limit. Returns once the task is there to report on ([TaskHandle.phase] may still be
     * [Phase.Running] while its run opens). A task of the app that does not work (done or idle)
     * gives way, as for a new task on the phone. Never throws but [kotlinx.coroutines.CancellationException]:
     * whatever kept the task from starting is an outcome. Cancelled while under way (the server
     * closing), it leaves the slot whole: the task started, or the slot as it was, never half open.
     */
    public suspend fun run(request: TaskRunRequest): TaskRunOutcome

    /**
     * The task [id] when the computer started it (`task_run`, or the task its phone tool calls run
     * in) and it is still the phone's current task, as a handle whose [TaskHandle.id] is [id]; else
     * `null`, as for a task the user started on the phone, or one left behind when the user opened a
     * new task. Throws only
     * [java.io.IOException], when the phone cannot tell; the call then gets an internal error.
     */
    public fun find(id: TaskId): TaskHandle?
}

/**
 * What `task_run` asks for, as the computer sent it.
 *
 * @property prompt the command, 1–4000 code points.
 * @property unattended whether no one watches the phone: it only ever makes the task stricter.
 * @property maxSteps the most steps a turn may take, or `null` for the app's own limit; a larger
 *   number than the app's limit does not raise it.
 */
public data class TaskRunRequest(
    val prompt: String,
    val unattended: Boolean,
    val maxSteps: Int?,
)

/** How `task_run` ended ([PhoneTasks.run]). */
public sealed interface TaskRunOutcome {
    /**
     * The task started.
     *
     * @property handle the task.
     */
    public data class Started(
        val handle: TaskHandle,
    ) : TaskRunOutcome

    /** The task slot is taken by a task of the phone that works. */
    public data object Busy : TaskRunOutcome

    /**
     * The task slot is taken by the computer's own tool task ([ClientTasks]), still alive.
     *
     * @property taskId that task, which the computer may end with `task_cancel`.
     */
    public data class ClientBusy(
        val taskId: TaskId,
    ) : TaskRunOutcome

    /**
     * No task can start, for [reason].
     *
     * @property reason why.
     */
    public data class Unavailable(
        val reason: Reason,
    ) : TaskRunOutcome {
        /** Why no task can start. */
        public enum class Reason {
            /** No main model is set up, or its settings cannot be used. */
            NO_MODEL,

            /** The main model's key must be entered again. */
            KEY_MISSING,

            /** The main model needs the user to sign in to its service on the phone first. */
            SIGN_IN_NEEDED,

            /** The task's session log could not be created. */
            STORAGE,

            /** Anything else. */
            UNEXPECTED,
        }
    }
}

/**
 * A task the computer may follow: one [PhoneTasks.find] or [PhoneTasks.run] gave. It stands for
 * task [id] alone, for good: [phase] and [log] are always that task's, also once [PhoneTasks.find]
 * no longer gives it (the user opened a new task on the phone), never those of a task that took
 * the slot since; [cancel] acts on that task only, and leaves a task that took the slot since
 * alone. That a new task taking the slot and a stop of the old one never mix is the
 * implementation's to make atomic.
 */
public interface TaskHandle {
    /** The task. */
    public val id: TaskId

    /** The task's phase across its runs: the current run's; [Phase.Running] while a run is being opened. */
    public val phase: StateFlow<Phase>

    /** The task's log as written so far. Throws [java.io.IOException] when it cannot be read. */
    public suspend fun log(): SessionLog

    /**
     * Stops the task's current run as the user's stop would (`StopCause.USER`), and returns once
     * it is stopped. The computer's tool task ends for good instead (its next call opens a new
     * one), and the server does not pause for it. Throws [java.io.IOException] when the stop could
     * not be completed (its record could not be written, say): whether the run stopped is then
     * unknown, and the call gets an internal error. Throws nothing else but
     * [kotlinx.coroutines.CancellationException].
     */
    public suspend fun cancel()
}
