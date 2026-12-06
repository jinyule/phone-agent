package dev.phoneagent.app.server

import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientTasks
import kotlinx.coroutines.flow.StateFlow

/** The server's [tasks], as the phone's task slot sees them. */
internal class ServerTasks(
    /** The computer's tasks of one start of the server. */
    val tasks: ClientTasks,
) : ExternalTasks {
    override val latest: StateFlow<TaskRuntime?> get() = tasks.latest

    override val working: StateFlow<Boolean> get() = tasks.working

    override val open: TaskId? get() = tasks.openTask

    override val opening: Boolean get() = tasks.opening

    override val paused: Boolean get() = tasks.paused.value

    override suspend fun pause(): Unit = tasks.pause()

    override suspend fun end(id: TaskId): Boolean = tasks.end(id)
}
