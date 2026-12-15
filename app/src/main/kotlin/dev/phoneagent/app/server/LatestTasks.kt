package dev.phoneagent.app.server

import dev.phoneagent.core.protocol.ClientTasks
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The computer's tasks of the server's latest start ([ToolServerHub]), also while it closes and
 * once it closed, until the next start takes their place ([next]): the user's [pause] and [allow]
 * go to them, so the next start begins paused as they are. None before the first start. Called
 * on any thread: one lock orders [next], [pause] and [allow], so each pause and allow goes either
 * to the tasks before a start, and counts for its tasks, or to its tasks.
 */
internal class LatestTasks {
    private val lock = Any()

    /** Read and written under [lock] only. */
    private var tasks: ServerTasks? = null

    /** Allows the latest tasks' calls again ([ServerTasks.allow]); nothing before the first start. */
    fun allow() {
        synchronized(lock) { tasks?.allow() }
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
     * has not allowed them since. Read, built and put in the place of those in one step under the
     * lock, [build] included, so a pause or an allow comes either before, and counts for these,
     * or after, and goes to these.
     */
    fun next(build: (pausedAtStart: Boolean) -> ClientTasks): ServerTasks =
        synchronized(lock) { ServerTasks(build(tasks?.paused == true)).also { tasks = it } }
}
