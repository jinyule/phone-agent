package dev.phoneagent.app.setup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
 * a new one. [ports] gives the ports as mDNS announces them while collected. Thread-safe.
 */
internal class PairingSearch(
    private val ports: () -> Flow<Int>,
    private val scope: CoroutineScope,
    private val config: SetupConfig,
    private val now: () -> Long,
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

    /** Starts the search, or moves its end to [SetupConfig.pairingSearchMs] from now. */
    fun extend() {
        synchronized(lock) {
            deadline = now() + config.pairingSearchMs
            if (running == null) {
                val search = ++searches
                running = scope.launch { search(search) }
            }
        }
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

    /** Ends the search now, as when its time is up: the user is done with pairing. */
    fun stop() {
        synchronized(lock) {
            running?.cancel()
            end()
        }
    }

    private suspend fun search(search: Long) {
        coroutineScope {
            val collecting =
                launch {
                    // A port a search that ended still delivers is not the next one's.
                    ports().collect { port ->
                        synchronized(lock) { if (search == searches && running != null) latest.value = port }
                    }
                }
            while (true) {
                // The end, and that it ended, under one lock: an extend after it starts a new search.
                val left =
                    synchronized(lock) {
                        if (search != searches) 0L else (deadline - now()).also { if (it <= 0) end() }
                    }
                if (left <= 0) break
                delay(left)
            }
            collecting.cancel()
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
