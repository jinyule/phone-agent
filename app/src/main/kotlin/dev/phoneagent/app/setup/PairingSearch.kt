package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The search for the port of the "Pair device with pairing code" dialog (design §3.2), which
 * announces it only while it is open. It runs from the first [extend] until
 * [SetupConfig.pairingSearchMs] after the last one: each user action on the way to pairing extends
 * it (going to pair, coming back to the pairing step, sending a code). Then it stops, forgets the
 * port and calls [ended] (which withdraws the pairing notification); an [extend] after that starts
 * a new one. Discovery that ends by itself, failed or not, ends the search so at once. [ports]
 * gives the ports as mDNS announces and withdraws them while collected: a port withdrawn is not
 * the one to pair with any more. Each [extend] tells [extended] where the search ends now, on
 * [now]'s clock (the pairing notification goes then), outside its lock. Thread-safe.
 */
internal class PairingSearch(
    private val ports: () -> Flow<PortChange>,
    private val scope: CoroutineScope,
    private val config: SetupConfig,
    private val now: () -> Long,
    private val extended: (Long) -> Unit = {},
    private val ended: () -> Unit,
) {
    private val lock = Any()

    /** Guarded by [lock]: the search under way, `null` once it ended. */
    private var running: Job? = null

    /** Guarded by [lock]. */
    private var deadline = 0L

    /** Guarded by [lock]: counts the searches started, so a port only counts for its own one. */
    private var searches = 0L

    private val latest = MutableStateFlow<Int?>(null)

    /** Whether a search is under way. */
    val searching: Boolean get() = synchronized(lock) { running != null }

    /**
     * [block] with whether a search is under way, under the lock its end takes: an end, [ended]
     * included, comes wholly before [block] or wholly after it. [block] must neither suspend nor
     * wait for another thread.
     */
    fun <T> whileSearching(block: (searching: Boolean) -> T): T = synchronized(lock) { block(running != null) }

    /** Starts the search, or moves its end to [SetupConfig.pairingSearchMs] from now. */
    fun extend() {
        val until =
            synchronized(lock) {
                deadline = now() + config.pairingSearchMs
                if (running == null) {
                    val search = ++searches
                    running = scope.launch { search(search) }
                }
                deadline
            }
        extended(until)
    }

    /**
     * Moves the end of the search under way to [SetupConfig.pairingSearchMs] from now, in the same
     * lock as its end: one that ended is not started again. Whether one was under way.
     */
    fun extendIfSearching(): Boolean {
        val until =
            synchronized(lock) {
                if (running == null) return false
                deadline = now() + config.pairingSearchMs
                deadline
            }
        extended(until)
        return true
    }

    /**
     * The port to pair with: the one announced last, or, when none is, the first one announced
     * within [SetupConfig.pairingPortWaitMs]; `null` when none is. Sending a code is a user
     * action: it [extend]s the search first, starting it when none runs.
     */
    suspend fun port(): Int? {
        extend()
        latest.value?.let { return it }
        return withTimeoutOrNull(config.pairingPortWaitMs) { latest.filterNotNull().first() }
    }

    /**
     * Ends the search now, as when its time is up: the user is done with pairing. Then runs [then]
     * under the same lock, so a [whileSearching] block, an [extend] or a [stop] on another thread
     * comes wholly before the end and [then] or wholly after them. [then] must neither suspend nor
     * wait for another thread, and must not take this search's lock again (call into it).
     */
    fun stop(then: () -> Unit = {}) {
        synchronized(lock) {
            running?.cancel()
            end()
            then()
        }
    }

    private suspend fun search(search: Long) {
        coroutineScope {
            val discovering =
                launch {
                    try {
                        // A port a search that ended still delivers is not the next one's.
                        ports().collect { change -> synchronized(lock) { if (current(search)) take(change) } }
                    } finally {
                        // Discovery that ended by itself ends its search; one this search ended is over already.
                        synchronized(lock) { if (current(search)) end() }
                    }
                }
            var going = true
            while (going) {
                // The end, and that it ended, under one lock: an extend after it starts a new search.
                val left =
                    synchronized(lock) {
                        if (!current(search)) 0L else (deadline - now()).also { if (it <= 0) end() }
                    }
                // Until the end, or until discovery ends by itself.
                going = left > 0 && withTimeoutOrNull(left) { discovering.join() } == null
            }
            discovering.cancel()
        }
    }

    /** Under [lock]: whether [search] is the one under way. */
    private fun current(search: Long): Boolean = search == searches && running != null

    /** Under [lock]: the port to pair with after [change]. */
    private fun take(change: PortChange) {
        when (change) {
            is PortChange.Announced -> latest.value = change.port
            is PortChange.Withdrawn -> if (latest.value == change.port) latest.value = null
        }
    }

    /** Under [lock]: nothing runs any more; the port it found goes with it. */
    private fun end() {
        if (running == null) return
        running = null
        latest.value = null
        ended()
    }
}
