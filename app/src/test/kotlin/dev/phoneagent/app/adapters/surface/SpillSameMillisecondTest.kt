@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.CHAT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.app.helper.MainArrivals
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.privileged.ArrivalKeys
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Two page changes of one task in one millisecond are two arrivals, told apart by the helper's
 * numbers (WP14 C r2 S1, C r3): the second one is judged too, also after the first one could not
 * be moved. wp04's and Codex's C r2 cells, asserting what should happen. A start of this app is
 * matched with the first of two arrivals of its app in one millisecond, by those numbers (Codex's
 * C r4 cell, C r5 L9).
 */
@RunWith(AndroidJUnit4::class)
class SpillSameMillisecondTest {
    private val rig = SpillRig()

    /** A page change of task 7, not the task on top before the action: a spill. */
    private val page = rig.spill.copy(at = SINCE + 300, from = SpillJudge.MAIN, sameTask = true)

    /**
     * An action during which [page] comes up; the first [failures] moves fail; then [second] comes
     * up, recorded after the action's verdicts, and the next snapshot checks late.
     */
    private suspend fun SpillWatch.firstMoveFailsThenAnotherPage(
        second: MainArrival,
        failures: Int,
    ) {
        var left = failures
        val move = rig.helper.move
        rig.helper.move = { task, display -> if (left-- > 0) false else move(task, display) }
        rig.inner.during = { rig.up(page) }
        act(rig.tap, null)
        rig.inner.during = {}
        rig.system.now = SINCE + 1_000
        rig.up(second)
        snapshot(SnapshotOptions())
    }

    @Test(timeout = 60_000)
    fun aStartIsMatchedWithTheFirstOfTwoArrivalsOfItsAppInOneMillisecond() =
        runTest(timeout = 30.seconds) {
            // Codex's C r4 twoSameMillisecondOwnLaunchCandidatesUseTheHelperSequenceOrder: two tasks
            // of CHAT come up in the same millisecond after this app's start of CHAT; the one the
            // helper numbered first is the start's, the other one is moved back.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
                rig.up(rig.spill.copy(basePackage = CHAT))
                rig.up(rig.spill.copy(basePackage = CHAT, taskId = 8))
            }

            rig.watch(this).act(rig.tap, null)

            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    @Test(timeout = 60_000)
    fun anotherPageInTheSameMillisecondAfterAFailedMoveIsMovedBack() =
        runTest(timeout = 30.seconds) {
            rig.watch(this).firstMoveFailsThenAnotherPage(page.copy(), failures = 1)

            assertEquals(listOf("moveTask 7 $AGENT", "moveTask 7 $AGENT"), rig.moves)
            assertEquals(7, rig.helper.top[AGENT])
            assertEquals(null, rig.helper.top[FakeHelperCore.MAIN_DISPLAY])
        }

    @Test(timeout = 60_000)
    fun anotherPageAMillisecondLaterAfterAFailedMoveIsMovedBack() =
        runTest(timeout = 30.seconds) {
            rig.watch(this).firstMoveFailsThenAnotherPage(page.copy(at = page.at + 1), failures = 1)

            assertEquals(7, rig.helper.top[AGENT])
            assertEquals(null, rig.helper.top[FakeHelperCore.MAIN_DISPLAY])
        }

    @Test(timeout = 60_000)
    fun anotherPageInTheSameMillisecondOnceTheTaskIsMovedIsNotMovedAgain() =
        runTest(timeout = 30.seconds) {
            // Its task is on the agent display by then, as the helper says (NOW).
            rig.watch(this).firstMoveFailsThenAnotherPage(page.copy(), failures = 0)

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
            assertEquals(7, rig.helper.top[AGENT])
        }

    @Test(timeout = 60_000)
    fun anotherPageOfTheSameTaskInTheSameMillisecondNeedsItsOwnVerdict() =
        runTest(timeout = 30.seconds) {
            // Codex's cell: every move fails, so each page is a spill still on the main display.
            val watch = rig.watch(this)
            rig.helper.move = { _, _ -> false }
            rig.inner.during = { rig.up(page) }
            watch.act(rig.tap, null)
            rig.inner.during = {}
            rig.system.now = page.at
            rig.up(page.copy())

            watch.snapshot(SnapshotOptions())

            assertEquals(listOf("moveTask 7 $AGENT", "moveTask 7 $AGENT"), rig.moves)
        }

    /**
     * A reply of the helper with one page change of task 7 for each of [activities], all in one
     * millisecond and alike in every array but ACTIVITY, which the app does not read, and SEQ.
     */
    private fun reply(vararg activities: String): Bundle =
        Bundle().apply {
            val n = activities.size
            putIntArray(ArrivalKeys.TASK, IntArray(n) { 7 })
            putStringArray(ArrivalKeys.PACKAGE, Array(n) { CHAT })
            putStringArray(ArrivalKeys.BASE_PACKAGE, Array(n) { CHAT })
            putStringArray(ArrivalKeys.ACTIVITY, arrayOf<String?>(*activities))
            putIntArray(ArrivalKeys.USER, IntArray(n) { 0 })
            putLongArray(ArrivalKeys.AT, LongArray(n) { SINCE + 300 })
            putIntArray(ArrivalKeys.FROM, IntArray(n) { SpillJudge.MAIN })
            putBooleanArray(ArrivalKeys.SAME_TASK, BooleanArray(n) { true })
            putBooleanArray(ArrivalKeys.STANDARD, BooleanArray(n) { true })
            putIntArray(ArrivalKeys.NOW, IntArray(n) { SpillJudge.MAIN })
            putLongArray(ArrivalKeys.SEQ, LongArray(n) { it.toLong() })
        }

    private val window = SpillJudge.Watch(SINCE, 6_000, topBefore = 3)

    private fun read(reply: Bundle): List<MainArrival> = checkNotNull(MainArrivals.of(reply)).arrivals

    @Test(timeout = 60_000)
    fun twoPagesOfOneTaskInOneMillisecondAreTwoArrivalsAsTheAppReadsThem() {
        val ledger = SpillLedger().apply { watching(window) }
        ledger.notJudged(read(reply("$CHAT.PageTwo")), window)
        val both = read(reply("$CHAT.PageTwo", "$CHAT.PageThree"))

        assertEquals(listOf(both[1]), ledger.notJudged(both, window))
    }

    @Test(timeout = 60_000)
    fun theSamePageAgainInOneMillisecondIsAnotherArrival() {
        // After A, page B, then A and B again, in one millisecond: the two B entries are alike but
        // for their numbers.
        val ledger = SpillLedger().apply { watching(window) }
        ledger.notJudged(read(reply("$CHAT.B")), window)
        val again = read(reply("$CHAT.B", "$CHAT.A", "$CHAT.B"))

        assertEquals(listOf(again[1], again[2]), ledger.notJudged(again, window))
    }
}
