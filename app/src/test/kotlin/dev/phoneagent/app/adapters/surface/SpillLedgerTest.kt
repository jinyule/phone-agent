package dev.phoneagent.app.adapters.surface

import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.helper.MainArrival
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * How [SpillLedger] tells the arrivals judged before from the others (WP14 C r2, C-S2): by the
 * helper's number of the arrival (C r3), not by its millisecond nor by its other fields, so not by
 * the display its task is on when read; that a watch judges only the arrivals in its window
 * (C-S1); and that one a move back did not get to is judged again (C r4 K3).
 */
class SpillLedgerTest {
    private val ledger = SpillLedger()
    private val first = SpillJudge.Watch(since = 1_000, windowMs = 6_000, topBefore = 3)
    private val arrival =
        MainArrival(
            7,
            "com.chat",
            0,
            at = 1_300,
            from = SpillJudge.NEW,
            sameTask = false,
            standard = true,
            now = 0,
            seq = 0,
        )

    @Test
    fun anArrivalIsJudgedOnce() {
        ledger.watching(first)

        assertEquals(listOf(arrival), ledger.notJudged(listOf(arrival), first))
        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival), first))
    }

    @Test
    fun anArrivalReadAgainWhileItsTaskIsOnAnotherDisplayIsTheSameArrival() {
        // L1: the helper reads where each task is at every call.
        ledger.watching(first)
        ledger.notJudged(listOf(arrival), first)

        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival.copy(now = AGENT)), first))
    }

    @Test
    fun anotherArrivalAtTheSameMillisecondIsNotJudgedYet() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival), first)
        val same = arrival.copy(taskId = 8, seq = 1)

        assertEquals(listOf(same), ledger.notJudged(listOf(arrival, same), first))
    }

    @Test
    fun twoArrivalsAlikeButForTheirNumberAreTwo() {
        // Two page changes of one task in one millisecond, as the app reads them (C r2 S1).
        ledger.watching(first)
        ledger.notJudged(listOf(arrival), first)
        val again = arrival.copy(seq = 1)

        assertEquals(listOf(again), ledger.notJudged(listOf(arrival, again), first))
        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival, again), first))
    }

    @Test
    fun anArrivalRecordedLaterWithAnEarlierStampIsNotJudgedYet() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival), first)
        val earlier = arrival.copy(taskId = 8, at = arrival.at - 1, seq = 1)

        assertEquals(listOf(earlier), ledger.notJudged(listOf(earlier, arrival), first))
    }

    @Test
    fun arrivalsBeforeTheNextWatchAreForgotten() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival), first)
        val next = first.copy(since = arrival.at + 1)

        ledger.watching(next)

        assertEquals(listOf(arrival), ledger.notJudged(listOf(arrival), next))
    }

    @Test
    fun anArrivalAtTheNextWatchsStartIsKept() {
        ledger.watching(first)
        ledger.notJudged(listOf(arrival), first)
        val next = first.copy(since = arrival.at)

        ledger.watching(next)

        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival), next))
    }

    @Test
    fun anArrivalAfterTheWatchIsLeftToTheWatchItIsIn() {
        // The late check of the first watch reads it after the second watch opened.
        val after = arrival.copy(at = first.since + first.windowMs + 1)
        val second = first.copy(since = after.at - 2)
        ledger.watching(first)

        assertEquals(listOf(after), ledger.notJudged(listOf(after), first))
        assertEquals(listOf(after), ledger.notJudged(listOf(after), first))
        ledger.watching(second)
        assertEquals(listOf(after), ledger.notJudged(listOf(after), second))
        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(after), second))
    }

    @Test
    fun anArrivalAtTheEndOfTheWatchIsJudgedByIt() {
        val last = arrival.copy(at = first.since + first.windowMs)
        ledger.watching(first)
        ledger.notJudged(listOf(last), first)

        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(last), first))
    }

    @Test
    fun anArrivalNotTriedIsJudgedAgainAndOnlyIt() {
        // A move back cut short before it (WP14 C r4 K3): the next look in its window takes it.
        val other = arrival.copy(taskId = 8, at = 1_400, seq = 1)
        ledger.watching(first)
        ledger.notJudged(listOf(arrival, other), first)

        ledger.untried(listOf(other))

        assertEquals(listOf(other), ledger.notJudged(listOf(arrival, other), first))
        assertEquals(emptyList<MainArrival>(), ledger.notJudged(listOf(arrival, other), first))
    }

    private companion object {
        const val AGENT = 11
    }
}
