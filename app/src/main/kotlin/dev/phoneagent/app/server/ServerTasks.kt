package dev.phoneagent.app.server

import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.PauseSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The server's [tasks], as the phone's task slot sees them. Their pauses are the tasks' own
 * ([ClientTasks.pauseRequests], [ClientTasks.pausePending]): one record, which the slot reads as
 * the tasks' lock and their driver do, so a pause asked for is seen alike by all of them.
 *
 * [changed] is called after each change of [paused] a pause makes: once it is asked for (before
 * it first suspends) and once it is over (gone through, withdrawn or cancelled); so the hub saves
 * the pause whichever way it came, the slot's included. A pause the tasks take on by themselves,
 * asked for by none of these, is told by [tellPauses]. An allow comes only through the hub
 * ([LatestTasks.allow]), which tells it itself.
 */
internal class ServerTasks(
    /** The computer's tasks of one start of the server. */
    val tasks: ClientTasks,
    private val changed: () -> Unit = {},
) : ExternalTasks {
    override val latest: StateFlow<TaskRuntime?> get() = tasks.latest

    override val working: StateFlow<Boolean> get() = tasks.working

    override val open: TaskId? get() = tasks.openTask

    override val opening: Boolean get() = tasks.opening

    override val paused: Boolean get() = tasks.pausePending || tasks.paused.value

    override val pauseRequests: Long get() = tasks.pauseRequests

    /** Pauses [tasks] ([ClientTasks.pause]), which counts it at once and then waits for their lock. */
    override suspend fun pause(): Unit = told { tasks.pause() }

    /** Pauses [tasks] for a command on the phone ([PauseSource.COMMAND]): allowing does not withdraw it. */
    override suspend fun takeOver(): Unit = told { tasks.pause(PauseSource.COMMAND) }

    /** Allows the computer's calls again ([ClientTasks.allow]); the pauses stay counted. */
    fun allow(): Unit = tasks.allow()

    override suspend fun end(id: TaskId): TaskRuntime? = tasks.end(id)

    /**
     * Calls [changed] as [ClientTasks.paused] is and at each change of it, whatever made it (the
     * task's run stopped straight by the user, say, which pauses the server with no pause asked
     * for), until cancelled: run for as long as the tasks' own work.
     */
    suspend fun tellPauses(): Nothing = tasks.paused.collect { changed() }

    /** Runs [pause], undispatched: [changed] once it is asked for, and again once it is over. */
    private suspend fun told(pause: suspend () -> Unit): Unit =
        coroutineScope {
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    pause()
                } finally {
                    changed()
                }
            }
            // Asked for by now, before it first suspended (it waits for the tasks' lock).
            changed()
        }
}
