package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.tools.ToolsConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Timings are checked when the port is configured, not when a wait goes wrong. */
class ScreenTimingsTest {
    private fun rejects(
        expected: String,
        timings: () -> ScreenTimings,
    ) {
        val error = assertThrows(IllegalArgumentException::class.java) { timings() }
        assertTrue(error.message, error.message!!.contains(expected))
    }

    @Test
    fun theDefaultsAreValid() {
        ScreenTimings()
    }

    @Test
    fun waitsMustBePositive() {
        rejects("clickUncertainMs") { ScreenTimings(clickUncertainMs = 0) }
        rejects("screenshotWaitMs") { ScreenTimings(screenshotWaitMs = 0) }
        rejects("quietMs") { ScreenTimings(quietMs = -1) }
    }

    @Test
    fun aClickIsOnlyUncertainAfterMoreThanTheQuietWindow() {
        rejects("clickUncertainMs") { ScreenTimings(quietMs = 300, clickUncertainMs = 300) }
    }

    @Test
    fun theLateWindowMayBeOffAndIsAtMostTheLaunchWait() {
        ScreenTimings(lateWindowMs = 0)
        ScreenTimings(launchWaitMs = 5_000, lateWindowMs = 5_000)
        rejects("lateWindowMs") { ScreenTimings(lateWindowMs = -1) }
        rejects("lateWindowMs") { ScreenTimings(launchWaitMs = 5_000, lateWindowMs = 5_001) }
    }

    @Test
    fun theLateDeadlineLeavesFiveSecondsOfTheToolsDefaultActionBudget() {
        assertEquals(20_000L, ToolsConfig().actionTimeoutMs)
        ScreenTimings(lateDeadlineMs = 1)
        ScreenTimings(lateDeadlineMs = 15_000)
        rejects("lateDeadlineMs") { ScreenTimings(lateDeadlineMs = 0) }
        rejects("lateDeadlineMs") { ScreenTimings(lateDeadlineMs = 15_001) }
    }

    @Test
    fun aReadMakesAtLeastOneNodeQueryAndFourThousandByDefault() {
        assertEquals(4_000, ScreenTimings().nodeBudget)
        ScreenTimings(nodeBudget = 1)
        rejects("nodeBudget") { ScreenTimings(nodeBudget = 0) }
    }

    @Test
    fun orderedPairsStayOrdered() {
        rejects("settleCapMs") { ScreenTimings(quietMs = 3_000, settleCapMs = 3_000) }
        rejects("longPressMs") { ScreenTimings(tapMs = 800, longPressMs = 800) }
        rejects("snapshotsKept") { ScreenTimings(snapshotsKept = 0) }
    }

    @Test
    fun aLongPressIsHeldForAtMostTheTenSecondsTheHelperInjects() {
        ScreenTimings(longPressMs = 800, longPressCapMs = 800)
        ScreenTimings(longPressCapMs = 10_000)
        rejects("longPressCapMs") { ScreenTimings(longPressMs = 800, longPressCapMs = 799) }
        rejects("longPressCapMs") { ScreenTimings(longPressCapMs = 10_001) }
        rejects("longPressMarginMs") { ScreenTimings(longPressMarginMs = 0) }
    }
}
