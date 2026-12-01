package dev.phoneagent.app.setup

/** When the automatic repairs of our accessibility service started, kept across processes. */
internal interface RepairLog {
    /** The start times kept, on [RepairBudget]'s clock; may read the disk. */
    fun read(): List<Long>

    /** Keeps [times] instead of what was kept. */
    fun write(times: List<Long>)
}

/**
 * How many automatic repairs of our accessibility service may still start (design §4.3, decisions
 * 11-21 02:3x): at most [limit] within any [windowMs], on [clock], counted across processes in
 * [log]. A service the system leaves stuck again after each repair, or one in a process that
 * keeps crashing, is then not repaired round and round.
 *
 * [clock] is the time since boot, which starts again at each boot, so a time kept from before a
 * restart may read as this boot's. One ahead of [clock] does not count, and goes with the next
 * repair that starts; one [clock] reaches first counts until it is [windowMs] old. At worst, after
 * a restart, [limit] repairs fewer start within one [windowMs], and the page says the service
 * keeps stopping, as when the budget is spent. Thread-safe.
 */
internal class RepairBudget(
    private val log: RepairLog,
    private val clock: () -> Long,
    private val limit: Int,
    private val windowMs: Long,
) {
    /** Starts a repair when the budget allows, keeping its time; says whether it did. */
    @Synchronized
    fun take(): Boolean {
        val now = clock()
        val recent = log.read().filter { it <= now && now - it < windowMs }
        if (recent.size >= limit) return false
        log.write(recent + now)
        return true
    }
}
