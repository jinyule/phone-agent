package dev.phoneagent.app.server

import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientTasks
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The server's [tasks], as the phone's task slot sees them. */
internal class ServerTasks(
    /** The computer's tasks of one start of the server. */
    val tasks: ClientTasks,
) : ExternalTasks {
    override val latest: StateFlow<TaskRuntime?> get() = tasks.latest

    override val working: StateFlow<Boolean> get() = tasks.working

    override val open: TaskId? get() = tasks.openTask

    override val opening: Boolean get() = tasks.opening

    private val requests = AtomicLong()

    /** The pauses asked for that have not gone through, nor been cancelled. */
    private val waiting = AtomicInteger()

    override val paused: Boolean get() = waiting.get() > 0 || tasks.paused.value

    override val pauseRequests: Long get() = requests.get()

    /** Pauses [tasks] ([ClientTasks.pause]), which waits for their lock; counted at once. */
    override suspend fun pause() {
        requests.incrementAndGet()
        waiting.incrementAndGet()
        try {
            tasks.pause()
        } finally {
            waiting.decrementAndGet()
        }
    }

    /** Allows the computer's calls again ([ClientTasks.allow]); the pauses stay counted. */
    fun allow(): Unit = tasks.allow()

    override suspend fun end(id: TaskId): Boolean = tasks.end(id)
}
