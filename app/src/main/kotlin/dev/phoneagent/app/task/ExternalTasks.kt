package dev.phoneagent.app.task

import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow

/**
 * The tasks a computer drives through the MCP server, as the phone's task slot sees them, while
 * the server runs.
 */
internal interface ExternalTasks {
    /** The latest run of the computer's current task; `null` before the first. */
    val latest: StateFlow<TaskRuntime?>

    /**
     * Whether the computer's task has work: a call queued or running (waiting for the user on the
     * phone included). Not while it waits for the computer's next call.
     */
    val working: StateFlow<Boolean>

    /**
     * The computer's current task unless it ended: the one its next call goes to, `null` when that
     * call opens a new one. Read on any thread; the task may end right after.
     */
    val open: TaskId?

    /**
     * Whether the computer's task is being opened ([dev.phoneagent.core.protocol.ClientTasks.opening]):
     * it may have taken the slot ([TaskSlot.claimForClient]) and not be [open] yet. Read on any
     * thread.
     */
    val opening: Boolean

    /**
     * Whether the user on the phone paused the computer ([pause]) and has not allowed it again
     * ([dev.phoneagent.core.protocol.ClientTasks.paused]), or asked for a pause that has not gone
     * through yet. Read on any thread.
     */
    val paused: Boolean

    /**
     * How many pauses the user on the phone asked for ([pause]) so far. It grows as a pause is
     * asked for, before that pause waits for anything, and allowing the computer again does not
     * take it back: what the computer asked for before a pause is not done after it, also once the
     * computer is allowed again. Read on any thread.
     */
    val pauseRequests: Long

    /**
     * The user on the phone stops the computer: its task's run is stopped, and its calls are
     * refused until the user allows them again. Returns once the stop is given, not once the run is
     * stopped. Counts the pause ([pauseRequests]) and makes [paused] true before it first suspends,
     * so a caller that starts it undispatched has it counted on return; a pause cancelled before
     * it went through is no longer [paused], and stays counted. So does one the user took back by
     * allowing the computer again before it went through: it stops nothing then, and the computer
     * is not paused.
     */
    suspend fun pause()

    /**
     * The phone takes over for a command of the user's own while the computer's task is shown: a
     * [pause] that the user allowing the computer again does not take back
     * ([dev.phoneagent.core.protocol.PauseSource.COMMAND]). Its caller stops the task's run itself
     * next, which is only right once the computer is paused; so this pause always goes through
     * unless it is cancelled, and the computer is paused by it also when it was allowed meanwhile.
     * Counted and [paused] as for [pause].
     */
    suspend fun takeOver()

    /**
     * The computer ends its task [id] (`task_cancel`): its run stops as for the user's stop, but
     * the task ends for good and the computer's calls are not refused for it. Returns once it
     * ended, with the run it ended with, its last, once that run is where it ended (stopped, or its
     * turn ended: done or idle); also, doing nothing, for a task [id] that ended already while no
     * task opened since. `null`, doing nothing, when [id] is none of those.
     */
    suspend fun end(id: TaskId): TaskRuntime?
}

/** The phone's task slot as the MCP server's owner shares it with the computer's tasks. */
internal interface SharedTaskSlot : TaskSlot {
    /**
     * Shares the slot with the computer's tasks of [tasks] from now on, no longer with those of the
     * server before; `null` while the MCP server does not run. [computer] names the computer the
     * server is for (compared by `equals`): a server that closes with [tasks] `null` and the same
     * [computer] starts anew for it, and a task that computer started is kept for the next server
     * served for it ([TaskController.serve]); `null` names none, and keeps nothing. Called on the
     * slot's thread. The latest run of the tasks before, until it has stopped, still holds the slot:
     * no computer's task takes it, and a command on the phone waits for it.
     *
     * A server served until now closed, or a task kept is not kept by this call: what that asks of
     * the slot is done by the job returned, `null` when there is nothing to do.
     */
    fun serve(
        tasks: ExternalTasks?,
        computer: Any? = null,
    ): Job?

    /**
     * The server served starts closing, before its connections and its tasks are waited for: from
     * now on, a task it asks for (`task_run`) opens no more, and one opening gets no command
     * ([TaskController.closing]). Called on any thread; [serve] follows.
     */
    fun closing() {
        // Nothing to do for a slot that starts no task for the server.
    }

    /**
     * Starts a task the computer asked for (`task_run`) with [command], opened with [options],
     * unless the slot is taken; never waits for the slot ([TaskController.run]).
     */
    suspend fun run(
        command: String,
        options: TaskOptions,
    ): RunStart

    /** The task [id] while the computer follows it and the chat shows it ([TaskController.find]); on any thread. */
    fun find(id: TaskId): TrackedTask?
}

/** Who opened the task the chat shows. */
internal enum class TaskOrigin {
    /** The user, with a command in the chat. */
    CHAT,

    /** A computer, with its tool calls through the MCP server. */
    COMPUTER,

    /**
     * A computer, with a command through the MCP server (`task_run`): a task like the chat's, on
     * the phone's model, which the computer follows.
     */
    RUN,
    ;

    /**
     * Whether the chat's commands go into a task of this origin: only into the user's own. A
     * command to a task the computer opened stops the computer's work and starts a new task
     * ([TaskController.send]); an answer to the task's question is not a command.
     */
    val takesCommands: Boolean
        get() = this == CHAT
}
