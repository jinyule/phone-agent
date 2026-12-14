package dev.phoneagent.app.server

import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.PauseSource
import kotlinx.coroutines.flow.StateFlow

/**
 * The server's [tasks], as the phone's task slot sees them. Their pauses are the tasks' own
 * ([ClientTasks.pauseRequests], [ClientTasks.pausePending]): one record, which the slot reads as
 * the tasks' lock and their driver do, so a pause asked for is seen alike by all of them.
 */
internal class ServerTasks(
    /** The computer's tasks of one start of the server. */
    val tasks: ClientTasks,
) : ExternalTasks {
    override val latest: StateFlow<TaskRuntime?> get() = tasks.latest

    override val working: StateFlow<Boolean> get() = tasks.working

    override val open: TaskId? get() = tasks.openTask

    override val opening: Boolean get() = tasks.opening

    override val paused: Boolean get() = tasks.pausePending || tasks.paused.value

    override val pauseRequests: Long get() = tasks.pauseRequests

    /** Pauses [tasks] ([ClientTasks.pause]), which counts it at once and then waits for their lock. */
    override suspend fun pause(): Unit = tasks.pause()

    /** Pauses [tasks] for a command on the phone ([PauseSource.COMMAND]): allowing does not withdraw it. */
    override suspend fun takeOver(): Unit = tasks.pause(PauseSource.COMMAND)

    /** Allows the computer's calls again ([ClientTasks.allow]); the pauses stay counted. */
    fun allow(): Unit = tasks.allow()

    override suspend fun end(id: TaskId): TaskRuntime? = tasks.end(id)
}
