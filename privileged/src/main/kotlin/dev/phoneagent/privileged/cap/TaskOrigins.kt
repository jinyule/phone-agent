package dev.phoneagent.privileged.cap

/**
 * Tasks a read of the task list saw off the agent's displays: the user's, and any other app's that
 * the helper did not start there. An app on an agent display can still take such a task by
 * starting one of its activities itself (a launcher trampoline does), which moves the task onto the
 * agent display; a release would then destroy it. So before an agent display is released, the
 * tasks on it that are recorded here go back to the main screen (phase1-architecture §3.5).
 *
 * [agentDisplays] are the displays that count as the agent's: the usable ones and those waiting for
 * cleanup, whose tasks are still the agent's. Task ids are not reused while the device runs, so the
 * record only grows until [clear]. A task a read left out (one cut at its limit) is not recorded.
 */
internal class TaskOrigins(
    private val agentDisplays: () -> Set<Int>,
) {
    private val lock = Any()
    private val outside = mutableSetOf<Int>()

    /** How many reads have begun; guarded by [lock]. */
    private var reads = 0L

    /** For each task [forget] was called on, how many reads had begun by then; guarded by [lock]. */
    private val forgottenAt = mutableMapOf<Int, Long>()

    /** How many reads had begun at the last [clear]; guarded by [lock]. */
    private var clearedAt = 0L

    /**
     * Begins one read of the list; call it before the list is taken. Returns what records the rows
     * of that read: the tasks that are not on an agent display. The agent's displays are read after
     * the list, so a display created since then holds no task of it. A task [forget] was called on
     * after the read began is not recorded from it: that list may show the task where it was before
     * the helper moved it. Nothing is recorded from a read that began before a [clear].
     */
    fun beginRead(): (List<TaskRow>) -> Unit {
        val started = synchronized(lock) { ++reads }
        return { rows -> saw(rows, started) }
    }

    private fun saw(
        rows: List<TaskRow>,
        started: Long,
    ) {
        val agents = agentDisplays()
        val seen = rows.filter { it.displayId !in agents }.map { it.taskId }
        synchronized(lock) {
            if (started > clearedAt) seen.filterTo(outside) { (forgottenAt[it] ?: 0L) < started }
        }
    }

    /**
     * Forgets [taskId]: the helper itself moved it onto an agent display from off them (a task handed
     * to the user and taken back, a spill brought back), so it is the agent's and goes with its display.
     * A read that began before this does not record it again; one that begins after does.
     */
    fun forget(taskId: Int) {
        synchronized(lock) {
            outside -= taskId
            forgottenAt[taskId] = reads
        }
    }

    /**
     * Forgets every task; used by `releaseAll` once every agent display, including those waiting for
     * cleanup, is released. While one is still held its tasks are kept for the next `releaseAll`. A
     * read that began before this records nothing, even when it is done after: its list may be from
     * before a [forget] this also forgets.
     */
    fun clear() {
        synchronized(lock) {
            outside.clear()
            forgottenAt.clear()
            clearedAt = reads
        }
    }

    /** Whether a read saw [taskId] off the agent's displays. */
    fun cameFromElsewhere(taskId: Int): Boolean = synchronized(lock) { taskId in outside }
}

/** What returning the tasks of agent displays to the main screen did. */
internal data class Returned(
    val moved: Int,
    val failed: Int,
) {
    override fun toString(): String = "$moved, failed $failed"
}

/**
 * Moves every task in [rows] that is on one of [displayIds] and [origins] saw elsewhere to the main
 * screen with [move], each on its own: one that fails (false, or a RuntimeException) is logged with
 * [log] and the others still go.
 */
@Suppress("TooGenericExceptionCaught") // A move may fail in any way; the display is released all the same.
internal fun returnTasks(
    rows: List<TaskRow>,
    displayIds: Set<Int>,
    origins: TaskOrigins,
    move: (Int) -> Boolean,
    log: (String, Throwable?) -> Unit,
): Returned {
    val tasks = rows.filter { it.displayId in displayIds && origins.cameFromElsewhere(it.taskId) }.map { it.taskId }
    val failed =
        tasks.count { taskId ->
            val moved =
                try {
                    move(taskId)
                } catch (e: RuntimeException) {
                    log("task $taskId could not be returned to the main screen", e)
                    return@count true
                }
            if (!moved) log("task $taskId could not be returned to the main screen", null)
            !moved
        }
    return Returned(tasks.size - failed, failed)
}
