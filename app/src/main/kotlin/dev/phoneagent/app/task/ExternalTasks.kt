package dev.phoneagent.app.task

import dev.phoneagent.core.agent.TaskRuntime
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
     * The user on the phone stops the computer: its task's run is stopped, and its calls are
     * refused until the user allows them again. Returns once the stop is given, not once the run is
     * stopped.
     */
    suspend fun pause()
}

/** The phone's task slot as the MCP server's owner shares it with the computer's tasks. */
internal interface SharedTaskSlot : TaskSlot {
    /**
     * Shares the slot with the computer's tasks of [tasks] from now on, no longer with those of the
     * server before; `null` while the MCP server does not run. Called on the slot's thread. The
     * latest run of the tasks before, until it has stopped, still holds the slot: no computer's
     * task takes it, and a command on the phone waits for it.
     */
    fun serve(tasks: ExternalTasks?)
}

/** Who opened the task the chat shows. */
internal enum class TaskOrigin {
    /** The user, with a command in the chat. */
    CHAT,

    /** A computer, with its tool calls through the MCP server. */
    COMPUTER,
}
