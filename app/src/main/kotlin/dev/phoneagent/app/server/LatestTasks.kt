package dev.phoneagent.app.server

import dev.phoneagent.core.protocol.ClientTasks
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The computer's tasks of the server's latest start ([ToolServerHub]), also while it closes and
 * once it closed, until the next start takes their place ([next]): the user's [pause] and [allow]
 * go to them, so the next start begins paused as they are. Before the process's first start, the
 * pause the user left when the process before went ([loaded]) stands in for them: the first start
 * begins paused by it, and an [allow] withdraws it. Called on any thread: one lock orders [next],
 * [pause], [allow] and [loaded], so each pause and allow goes either to the tasks before a start,
 * and counts for its tasks, or to its tasks.
 *
 * [paused] tells whether the computer is paused as the user left it; [changed] is called, outside
 * the lock, after each change that may have changed it, so its owner can save it.
 */
internal class LatestTasks(
    private val changed: () -> Unit = {},
) {
    private val lock = Any()

    /** Read and written under [lock] only. */
    private var tasks: ServerTasks? = null

    /**
     * The pause carried from the process before ([loaded]), for the first start; `false` once the
     * user allowed the computer before it, `null` while neither. Read and written under [lock] only.
     */
    private var carried: Boolean? = null

    private val pausedNow = MutableStateFlow<Boolean?>(null)

    /**
     * Whether the computer is paused as the user left it: the latest tasks' pause
     * ([ServerTasks.paused], one still waiting for their lock included); before the first start
     * the one carried ([loaded]); `null` while neither is known. Set under the lock.
     */
    val paused: StateFlow<Boolean?> = pausedNow.asStateFlow()

    /**
     * The pause the user left when the process before went ([PauseRecord]): the first start begins
     * paused when it says so. Taken only while nothing else is known: once the user allowed the
     * computer, a pause read late does not undo that; once a start began, its tasks say how the
     * pause stands, and what was carried is read no more.
     */
    fun loaded(paused: Boolean) {
        told { if (carried == null) carried = paused }
    }

    /**
     * Allows the latest tasks' calls again ([ServerTasks.allow]); before the first start, withdraws
     * the pause carried ([loaded]), so that start is not paused.
     */
    fun allow() {
        told {
            val latest = tasks
            if (latest == null) carried = false else latest.allow()
        }
    }

    /**
     * Pauses the latest tasks ([ClientTasks.pause]): asked for before this first suspends, and
     * before a start that comes meanwhile reads it ([next]). Nothing before the first start.
     */
    suspend fun pause(): Unit =
        coroutineScope {
            // Undispatched under the lock: the pause is counted before the next start reads it.
            synchronized(lock) { tasks?.let { launch(start = CoroutineStart.UNDISPATCHED) { it.pause() } } }
        }

    /**
     * A start's tasks, which [build] makes paused at the start when asked: when the user paused
     * the latest tasks ([ServerTasks.paused], a pause still waiting for their lock included) and
     * has not allowed them since; for the first start, when the pause carried says so ([loaded]).
     * Read, built and put in the place of those in one step under the lock, [build] included, so a
     * pause or an allow comes either before, and counts for these, or after, and goes to these.
     */
    fun next(build: (pausedAtStart: Boolean) -> ClientTasks): ServerTasks =
        told {
            val paused = tasks?.paused ?: (carried == true)
            ServerTasks(build(paused), ::refresh).also { tasks = it }
        }

    /** Reads [paused] anew: the latest tasks' pause changed ([ServerTasks]' own changes). */
    private fun refresh() {
        told {}
    }

    /** Runs [step] under the lock, then [paused] read anew there, then [changed] outside it. */
    private inline fun <T> told(step: () -> T): T {
        val result =
            synchronized(lock) {
                step().also { pausedNow.value = tasks?.paused ?: carried }
            }
        changed()
        return result
    }
}
