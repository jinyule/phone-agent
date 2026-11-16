package dev.phoneagent.app.adapters.surface

import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.helper.MainArrival
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * How [SpillLedger] tells the arrivals judged before from the others (WP14 C r2, C-S2): by the
 * arrival itself, not by its millisecond, and without the display its task is on when read.
 */
class SpillLedgerTest {
    private val ledger = SpillLedger()
    private val first = SpillJudge.Watch(since = 1_000, windowMs = 6_000, topBefore = 3)
    private val arrival =
        MainArrival(7, "com.chat", 0, at = 1_300, from = SpillJudge.NEW, sameTask = false, standard = true, now = 0)

    @Test
    fun anArrivalIsJudgedOnce() {
        ledger.watching(first)

        assertEquals(listOf(arrival), ledger.notJudged(listOf(arrival)))
        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival)))
    }

    @Test
    fun anArrivalReadAgainWhileItsTaskIsOnAnotherDisplayIsTheSameArrival() {
        // L1: the helper reads where each task is at every call.
        ledger.watching(first)
        ledger.notJudged(listOf(arrival))

        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival.copy(now = AGENT))))
    }

    @Test
    fun anotherArrivalAtTheSameMillisecondIsNotJudgedYet() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival))
        val same = arrival.copy(taskId = 8)

        assertEquals(listOf(same), ledger.notJudged(listOf(arrival, same)))
    }

    @Test
    fun anArrivalRecordedLaterWithAnEarlierStampIsNotJudgedYet() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival))
        val earlier = arrival.copy(taskId = 8, at = arrival.at - 1)

        assertEquals(listOf(earlier), ledger.notJudged(listOf(earlier, arrival)))
    }

    @Test
    fun arrivalsBeforeTheNextWatchAreForgotten() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival))

        ledger.watching(first.copy(since = arrival.at + 1))

        assertEquals(listOf(arrival), ledger.notJudged(listOf(arrival)))
    }

    @Test
    fun anArrivalAtTheNextWatchsStartIsKept() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival))

        ledger.watching(first.copy(since = arrival.at))

        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival)))
    }

    private companion object {
        const val AGENT = 11
    }
}
