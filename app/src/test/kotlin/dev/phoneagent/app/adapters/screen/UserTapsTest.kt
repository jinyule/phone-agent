package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.adapters.screen.SpillJudge.Tap
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.MainArrival
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the user's taps on the main display keep for the spill watch (WP14 design §4.2). */
class UserTapsTest {
    private val taps = UserTaps(OWN)

    private fun event(
        type: Int = AccessibilityEvent.TYPE_VIEW_CLICKED,
        pkg: String? = CHAT,
        at: Long = 1_000,
        displayId: Int = SpillJudge.MAIN,
    ) = A11yEvent(displayId, type, pkg, "android.widget.Button", windowId = 5, at = at)

    @Test
    fun clicksLongClicksAndTouchesOnTheMainDisplayAreKeptWithTheirTimeAndPackage() {
        taps.recordUntil(5_000)

        taps.offer(event(at = 1_000))
        taps.offer(event(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, at = 1_200))
        taps.offer(event(AccessibilityEvent.TYPE_TOUCH_INTERACTION_START, pkg = null, at = 1_400))

        assertEquals(listOf(Tap(1_000, CHAT), Tap(1_200, CHAT), Tap(1_400, null)), taps.recent())
    }

    @Test
    fun otherEventsAndOtherDisplaysAreNoTapsOfTheUser() {
        taps.recordUntil(5_000)

        taps.offer(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        taps.offer(event(AccessibilityEvent.TYPE_VIEW_SCROLLED))
        // The agent's own presses on its display.
        taps.offer(event(displayId = 12))

        assertEquals(emptyList<Tap>(), taps.recent())
    }

    @Test
    fun aClickInThisAppIsNotKeptButATouchOnItIs() {
        taps.recordUntil(5_000)

        taps.offer(event(pkg = OWN))
        taps.offer(event(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, pkg = OWN))
        taps.offer(event(AccessibilityEvent.TYPE_TOUCH_INTERACTION_START, pkg = OWN, at = 1_500))

        assertEquals(listOf(Tap(1_500, OWN)), taps.recent())
    }

    // This app starting another app for the user.

    /** An arrival of [pkg] (its top page's app, and its task's [base]) at [at], the helper's [seq]-th. */
    private fun arrival(
        seq: Long,
        at: Long = 1_400,
        pkg: String = SETTINGS,
        base: String = pkg,
        task: Int = 8,
    ) = MainArrival(
        task,
        pkg,
        0,
        at,
        from = SpillJudge.NEW,
        sameTask = false,
        standard = true,
        now = 0,
        basePackage = base,
        seq = seq,
    )

    /** The helper the arrivals are read from, and a new one that got its pid. */
    private val old = FakeHelperCore(pid = HELPER)
    private val samePid = FakeHelperCore(pid = HELPER)

    private fun launched(
        arrival: MainArrival,
        helper: HelperCore = old,
    ) = taps.launchedForUser(arrival, helper, VALID_MS)

    @Test
    fun aStartForTheUserIsNoTap() {
        taps.recordUntil(5_000)

        taps.ownLaunch(1_000, SETTINGS)

        assertEquals(emptyList<Tap>(), taps.recent())
    }

    @Test
    fun aStartForTheUserVouchesForTheFirstArrivalOfThatApp() {
        taps.ownLaunch(1_000, SETTINGS)

        assertEquals("the first", true, launched(arrival(5)))
        assertEquals("read again", true, launched(arrival(5).copy(now = 11)))
        assertEquals("a second one", false, launched(arrival(6, at = 1_600, task = 9)))
        assertEquals("the first, read once more", true, launched(arrival(5)))
    }

    @Test
    fun aStartForTheUserDoesNotVouchForAnotherApp() {
        taps.ownLaunch(1_000, SETTINGS)

        assertEquals(false, launched(arrival(5, pkg = CHAT)))
        assertEquals("nor is it used up by one", true, launched(arrival(6)))
    }

    @Test
    fun anArrivalOfTheAppStartedUnderAnotherAppsPageCounts() {
        // A permission dialog on top of the task Settings was started in.
        taps.ownLaunch(1_000, SETTINGS)

        assertEquals(true, launched(arrival(5, pkg = GRANT, base = SETTINGS)))
    }

    @Test
    fun aStartVouchesFromItsTimeUpToTheTimeGivenAfterIt() {
        val starts = listOf(1_000L, 2_000L, 3_000L)
        starts.forEach { taps.ownLaunch(it, SETTINGS) }

        val before = launched(arrival(5, at = starts[0] - 1))
        val atStart = launched(arrival(6, at = starts[0]))
        val atEnd = launched(arrival(7, at = starts[1] + VALID_MS))
        val after = launched(arrival(8, at = starts[2] + VALID_MS + 1))

        assertEquals(listOf(false, true, true, false), listOf(before, atStart, atEnd, after))
    }

    @Test
    fun twoStartsOfOneAppVouchForTwoArrivals() {
        taps.ownLaunch(1_000, SETTINGS)
        taps.ownLaunch(1_100, SETTINGS)

        val answers = listOf(arrival(5), arrival(6, task = 9), arrival(7, task = 10)).map { launched(it) }

        assertEquals(listOf(true, true, false), answers)
    }

    @Test
    fun twoStartsOfOneAppInTheSameMillisecondEachVouchOnce() {
        // Two starts alike in every field are two, whatever equality OwnLaunch has: each is matched
        // with its own arrival, the first arrival read again is still vouched for, and a third
        // arrival gets neither.
        taps.ownLaunch(1_000, CHAT)
        taps.ownLaunch(1_000, CHAT)
        val first = arrival(0, at = 1_200, pkg = CHAT, task = 7)
        val arrivals = listOf(first, first, first.copy(taskId = 8, seq = 1), first.copy(taskId = 9, seq = 2))

        assertEquals(listOf(true, true, true, false), arrivals.map { launched(it) })
    }

    @Test
    fun theOldestStartNotMatchedYetIsTheOneMatched() {
        // Two starts of Settings; the first arrival takes the older one, so the
        // later start still covers the second arrival, which the older one no longer would.
        taps.ownLaunch(1_000, SETTINGS)
        taps.ownLaunch(1_500, SETTINGS)

        val answers = listOf(arrival(0, at = 1_600), arrival(1, at = 3_200, task = 9)).map { launched(it) }

        assertEquals(listOf(true, true), answers)
    }

    @Test
    fun theSameNumberFromAnotherHelperIsAnotherArrival() {
        // A helper that starts again numbers from 0 again; this record outlives it.
        taps.ownLaunch(1_000, SETTINGS)
        launched(arrival(5), helper = old)

        assertEquals(false, launched(arrival(5, at = 1_500, task = 9), helper = FakeHelperCore(pid = HELPER + 1)))
        assertEquals(true, launched(arrival(5), helper = old))
    }

    @Test
    fun aNewHelperWithTheOldPidIsNotVouchedForByTheOldMatch() {
        // A new helper process that got the old one's pid and numbers from 0 again. Its number
        // alone does not make an arrival the one matched: the start's app and time must fit it too.
        taps.ownLaunch(1_000, SETTINGS)
        launched(arrival(0))

        val answers =
            mapOf(
                "another app an hour later" to arrival(0, at = 1_000 + HOUR_MS, pkg = CHAT),
                "another app 60 s later" to arrival(0, at = 1_000 + 60_000, pkg = CHAT),
                "the same app an hour later" to arrival(0, at = 1_000 + HOUR_MS),
                "another app within the time" to arrival(0, at = 1_500, pkg = CHAT),
                "the same app within the time" to arrival(0, at = 1_500, task = 9),
            ).mapValues { (_, it) -> launched(it, helper = samePid) }

        assertEquals(answers.mapValues { false }, answers)
        assertEquals("the arrival matched, read again", true, launched(arrival(0)))
    }

    @Test
    fun aNewHelperWithTheOldPidWithinTheTimeAStartIsGivenIsNotTakenForTheOldOne() {
        // The old helper's arrival 0 of Chat is matched with the start at 1000. A new helper got
        // the old one's pid and numbers from 0 again; its 0, of Chat at 1500, also fits that start,
        // but it is another arrival: the start at 1400 vouches for it, and none is left for the
        // next task of Chat.
        taps.ownLaunch(1_000, CHAT)
        val first = launched(arrival(0, at = 1_200, pkg = CHAT))
        taps.ownLaunch(1_400, CHAT)
        val newFirst = launched(arrival(0, at = 1_500, pkg = CHAT, task = 9), helper = samePid)
        val newSecond = launched(arrival(1, at = 1_800, pkg = CHAT, task = 10), helper = samePid)

        assertEquals(listOf(true, true, false), listOf(first, newFirst, newSecond))
        assertEquals("the old arrival, read again", true, launched(arrival(0, at = 1_200, pkg = CHAT)))
    }

    @Test
    fun aNextPageOfAStartsTaskIsAskedFirstAndUsesUpAnotherStartItFits() {
        // Two starts of Settings; the first one's task turns a page, which uses the second start up;
        // then another task of Settings, vouched for by no start, is pulled back.
        taps.ownLaunch(1_000, SETTINGS)
        taps.ownLaunch(1_050, SETTINGS)
        val first = arrival(0, at = 1_100)
        val page = first.copy(seq = 1, at = 1_200, from = SpillJudge.MAIN, sameTask = true)
        val other = arrival(2, at = 1_300, task = 9)
        val asked = ArrayList<Long>()
        val hand =
            SpillJudge.Hand(emptyList()) {
                asked += it.seq
                launched(it)
            }

        val verdicts =
            SpillJudge.decide(
                listOf(first, page, other),
                SpillJudge.Watch(1_000, 6_000, topBefore = 3),
                OWN,
                emptySet(),
                hand,
            )

        assertEquals(listOf(SpillJudge.Verdict.PullBack(other)), verdicts)
        assertEquals(listOf(0L, 1L, 2L), asked)
    }

    @Test
    fun aNewStartVouchesForTheArrivalOfANewHelperWhoseNumberAnOldMatchHolds() {
        // The old helper's arrival 0 was matched with a start of Settings; an hour later a new
        // helper got the same pid and numbers from 0. This app starts Chat for the user: Chat's
        // first arrival is the new helper's 0, then another task of Chat.
        taps.ownLaunch(1_000, SETTINGS)
        val before = launched(arrival(0))
        taps.ownLaunch(1_000 + HOUR_MS, CHAT)
        val first = launched(arrival(0, at = 1_000 + HOUR_MS + 200, pkg = CHAT), helper = samePid)
        val next = launched(arrival(1, at = 1_000 + HOUR_MS + 300, pkg = CHAT, task = 9), helper = samePid)

        assertEquals(listOf(true, true, false), listOf(before, first, next))
        assertEquals(
            "the new arrival, read again",
            true,
            launched(arrival(0, at = 1_000 + HOUR_MS + 200, pkg = CHAT), helper = samePid),
        )
    }

    @Test
    fun aNewStartVouchesForTheArrivalOfANewHelperAlsoWhenTheOldMatchHoldsAnotherNumber() {
        // The control to the cell above.
        taps.ownLaunch(1_000, SETTINGS)
        val old = launched(arrival(5))
        taps.ownLaunch(1_000 + HOUR_MS, CHAT)
        val first = launched(arrival(0, at = 1_000 + HOUR_MS + 200, pkg = CHAT))
        val next = launched(arrival(1, at = 1_000 + HOUR_MS + 300, pkg = CHAT, task = 9))

        assertEquals(listOf(true, true, false), listOf(old, first, next))
    }

    @Test
    fun aRevokedStartVouchesForNoArrival() {
        val failed = taps.ownLaunch(1_000, SETTINGS)

        taps.revoke(failed)

        assertEquals(false, launched(arrival(5)))
    }

    @Test
    fun aStartRevokedAfterItsArrivalNoLongerVouchesForIt() {
        val failed = taps.ownLaunch(1_000, SETTINGS)
        launched(arrival(5))

        taps.revoke(failed)
        taps.revoke(failed)

        assertEquals(false, launched(arrival(5)))
    }

    @Test
    fun revokingOneStartLeavesTheOthersAndTheUsersTaps() {
        taps.recordUntil(5_000)
        taps.offer(event(at = 1_000))
        val failed = taps.ownLaunch(1_000, SETTINGS)
        taps.ownLaunch(1_000, SETTINGS)

        taps.revoke(failed)

        assertEquals(listOf(Tap(1_000, CHAT)), taps.recent())
        assertEquals(
            "the other start",
            listOf(true, false),
            listOf(arrival(5), arrival(6, task = 9)).map { launched(it) },
        )
    }

    @Test
    fun theLatestStartsAreKeptAtMost() {
        val apps = (0..UserTaps.LAUNCHES_KEPT).map { "com.app$it" }
        taps.ownLaunch(1_000, apps[0])
        launched(arrival(0, pkg = apps[0]))
        apps.drop(1).forEach { taps.ownLaunch(1_100, it) }

        val oldest = launched(arrival(0, pkg = apps[0]))
        val others = apps.drop(1).mapIndexed { i, app -> launched(arrival(i + 1L, pkg = app, task = 10 + i)) }

        assertEquals("the oldest went, with its arrival", false, oldest)
        assertEquals(List(UserTaps.LAUNCHES_KEPT) { true }, others)
    }

    @Test
    fun onlyTapsUpToTheEndAWatchAskedForAreKept() {
        taps.offer(event(at = 900))
        taps.recordUntil(2_000)
        taps.offer(event(at = 2_000))
        taps.offer(event(at = 2_001))
        taps.recordUntil(1_000)
        taps.offer(event(at = 1_999))

        assertEquals("an earlier end does not shorten it", listOf(Tap(2_000, CHAT), Tap(1_999, CHAT)), taps.recent())
    }

    @Test
    fun theLatestTapsAreKeptAtMost() {
        taps.recordUntil(Long.MAX_VALUE)

        repeat(UserTaps.KEPT + 3) { taps.offer(event(at = it.toLong())) }

        assertEquals((3L until UserTaps.KEPT + 3L).map { Tap(it, CHAT) }, taps.recent())
    }

    private companion object {
        const val CHAT = "com.chat"
        const val OWN = "dev.phoneagent"
        const val SETTINGS = "com.android.settings"
        const val GRANT = "com.google.android.permissioncontroller"
        const val HELPER = 100
        const val VALID_MS = 2_000L
        const val HOUR_MS = 3_600_000L
    }
}
