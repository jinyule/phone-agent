package dev.phoneagent.app.adapters.screen

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The accessibility gestures sent to each display that may still be under way in the system: one
 * is in flight from when it is sent ([begin]) until its answer was seen ([Flight.end]) or its limit
 * passed, whichever comes first. A gesture whose caller stopped waiting for the answer (a stop, a
 * timeout) is no longer seen to end, so it counts as in flight until its limit, the gesture's own
 * time and a margin ([Actuator], [ScreenTimings.gestureSlackMs]). That a task's calls run one at
 * a time says nothing of this: a call that gave up on its gesture has ended while the system may
 * still be making it.
 *
 * @param timers where each flight's limit is kept.
 */
internal class GestureFlights(
    timers: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + timers)
    private val counts = MutableStateFlow<Map<Int, Int>>(emptyMap())

    /** Whether a gesture sent to [displayId] is in flight, as it changes. */
    fun busy(displayId: Int): Flow<Boolean> = counts.map { displayId in it }.distinctUntilChanged()

    /** Whether a gesture sent to [displayId] is in flight now. */
    fun isBusy(displayId: Int): Boolean = displayId in counts.value

    /** A gesture sent to [displayId] now, in flight until it [Flight.end]s or [limitMs] passed. */
    fun begin(
        displayId: Int,
        limitMs: Long,
    ): Flight {
        counts.update { it + (displayId to (it[displayId] ?: 0) + 1) }
        val flight = Flight(displayId)
        flight.limit =
            scope.launch {
                delay(limitMs)
                flight.end()
            }
        return flight
    }

    /** One gesture in flight. */
    inner class Flight internal constructor(
        private val displayId: Int,
    ) {
        private val ended = AtomicBoolean(false)
        internal var limit: Job? = null

        /** Its answer was seen: it is no longer in flight. Only the first call counts. */
        fun end() {
            if (!ended.compareAndSet(false, true)) return
            limit?.cancel()
            counts.update { now ->
                val left = (now[displayId] ?: 1) - 1
                if (left > 0) now + (displayId to left) else now - displayId
            }
        }
    }
}

/** The gestures in flight of the whole process: every port's [Actuator] sends through it. */
internal val processGestureFlights: GestureFlights = GestureFlights()
