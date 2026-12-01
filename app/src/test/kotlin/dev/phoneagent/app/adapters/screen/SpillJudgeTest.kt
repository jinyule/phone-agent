package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.adapters.screen.SpillJudge.Tap
import dev.phoneagent.app.adapters.screen.SpillJudge.Verdict.InUse
import dev.phoneagent.app.adapters.screen.SpillJudge.Verdict.PullBack
import dev.phoneagent.app.helper.MainArrival
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The spill verdicts (WP14 design §4.2): each condition that makes an arrival no spill, and each of
 * the two that leave it with the user, alone in its own test; cases follow Mika's tests of
 * MainScreenSpill (commit d756686), written anew.
 */
class SpillJudgeTest {
    private val since = 10_000L
    private val watch = SpillJudge.Watch(since, windowMs = 6_000, topBefore = 3)
    private val homes = setOf(HOME)

    /** A new task of [CHAT] on top of the main display, half a second into the watch: a spill. */
    private val spill =
        MainArrival(
            7,
            CHAT,
            0,
            at = since + 500,
            from = SpillJudge.NEW,
            sameTask = false,
            standard = true,
            now = 0,
            seq = 0,
        )

    private fun decide(
        vararg arrivals: MainArrival,
        watch: SpillJudge.Watch = this.watch,
        taps: List<Tap> = emptyList(),
    ) = SpillJudge.decide(arrivals.toList(), watch, OWN, homes, SpillJudge.Hand(taps))

    @Test
    fun aNewTaskOnTheMainDisplayRightAfterTheActionIsPulledBack() {
        assertEquals(listOf(PullBack(spill)), decide(spill))
    }

    @Test
    fun aTaskOfTheMainDisplayBroughtToTheFrontIsPulledBackToo() {
        // The system brought the app's task in the background of the main display to the front.
        val brought = spill.copy(from = SpillJudge.MAIN)

        assertEquals(listOf(PullBack(brought)), decide(brought))
    }

    @Test
    fun anArrivalBeforeTheActionStartedIsNotItsSpill() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(at = since - 1)))
        assertEquals("the start itself counts", 1, decide(spill.copy(at = since)).size)
    }

    @Test
    fun anArrivalAfterTheWindowIsNotTheActionsSpill() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(at = since + 6_001)))
        assertEquals("the window's end itself counts", 1, decide(spill.copy(at = since + 6_000)).size)
    }

    @Test
    fun anArrivalWithoutAPackageIsNotASpill() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(packageName = null)))
    }

    @Test
    fun aPageThatIsNoOrdinaryAppIsNotASpill() {
        // A launcher, recents, the assistant.
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(standard = false)))
    }

    @Test
    fun anExcludedPackageIsNotASpill() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(packageName = OWN)))
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(packageName = HOME)))
    }

    @Test
    fun aPageOnTopOfThisAppsOwnTaskIsLeftAloneNotInUse() {
        // This app's page on top before the action starts another app's page in its own task.
        val settings =
            spill.copy(taskId = 3, packageName = SETTINGS, basePackage = OWN, from = SpillJudge.MAIN, sameTask = true)

        assertEquals(emptyList<SpillJudge.Verdict>(), decide(settings))
    }

    @Test
    fun aTaskStartedWithThisAppIsNotASpill() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(packageName = SETTINGS, basePackage = OWN)))
    }

    @Test
    fun aTaskStartedWithAHomeAppIsStillASpill() {
        val started = spill.copy(basePackage = HOME)

        assertEquals(listOf(PullBack(started)), decide(started))
    }

    @Test
    fun aTaskFromAnotherDisplayIsATakeoverNotASpill() {
        // A handoff, or the user taking the agent's app from recents: moved from an agent display.
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(from = AGENT)))
    }

    @Test
    fun aTaskNoLongerOnTheMainDisplayIsLeftAlone() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(now = AGENT)))
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(now = -1)))
    }

    @Test
    fun aTapOfTheUserOnTheMainDisplayWithinTheWatchMeansTheUserOpenedIt() {
        val opened = spill.copy(at = since + 900)

        assertEquals(emptyList<SpillJudge.Verdict>(), decide(opened, taps = listOf(Tap(since + 400, OTHER))))
        assertEquals(
            "a tap before the action is not this one's",
            1,
            decide(opened, taps = listOf(Tap(since - 100, OTHER))).size,
        )
    }

    @Test
    fun goingHomeWithinTheWatchMeansTheUserOpenedWhatCameNext() {
        // From the home screen or the notifications: neither needs a click of an app.
        val home = spill.copy(taskId = 2, packageName = HOME, at = since + 300, standard = false)
        val opened = spill.copy(at = since + 900)

        assertEquals(emptyList<SpillJudge.Verdict>(), decide(home, opened))
        val homeLater = home.copy(at = since + 1_200)
        assertEquals("going home after it came is no sign", listOf(PullBack(opened)), decide(homeLater, opened))
    }

    // A spill the user then opens again: the earlier verdict on its task goes with the user's hand.

    private val home = spill.copy(taskId = 2, packageName = HOME, at = since + 2_500, standard = false)
    private val reopened = spill.copy(from = SpillJudge.MAIN, at = since + 3_000)

    @Test
    fun aSpillTheUserWentHomeFromAndOpenedAgainIsLeftWithTheUser() {
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill, home, reopened))
    }

    @Test
    fun aSpillTheUserOpenedAgainFromTheHomeScreensIconIsLeftWithTheUser() {
        val icon = listOf(Tap(since + 2_500, HOME))

        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill, reopened, taps = icon))
    }

    @Test
    fun aSpillThisAppOpenedAgainForTheUserIsLeftWithTheUser() {
        val link = listOf(Tap(since + 2_500, OWN))

        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill, reopened, taps = link))
    }

    @Test
    fun anAppTheUserOpenedFromTheHomeScreenIsNoSpill() {
        // The control: the same home screen and reopening, with no spill before them.
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(home, reopened))
    }

    @Test
    fun aSpillComingAgainAfterTheWindowIsStillPulledBack() {
        assertEquals(listOf(PullBack(spill)), decide(spill, reopened.copy(at = since + 6_001)))
    }

    @Test
    fun aSpillComingAgainAsNoOrdinaryPageIsStillPulledBack() {
        assertEquals(listOf(PullBack(spill)), decide(spill, reopened.copy(standard = false)))
    }

    @Test
    fun anAppOpenedForTheUserStaysSoWhenTheUserOpensItAgain() {
        val page = spill.copy(taskId = 3, from = SpillJudge.MAIN, sameTask = true)

        assertEquals(listOf(InUse(page)), decide(page, home, page.copy(at = since + 3_000)))
    }

    @Test
    fun theUserTappingTheAppThatCameUpLeavesItWithTheUser() {
        val popup = spill.copy(at = since + 900)

        assertEquals(listOf(InUse(popup)), decide(popup, taps = listOf(Tap(since + 1_500, CHAT))))
        val elsewhere = listOf(Tap(since + 1_500, OTHER))
        assertEquals("a tap on another app tells nothing", listOf(PullBack(popup)), decide(popup, taps = elsewhere))
    }

    @Test
    fun aNewPageOfTheAppOnTopBeforeTheActionIsLeftForTheUser() {
        val page = spill.copy(taskId = 3, from = SpillJudge.MAIN, sameTask = true)

        assertEquals(listOf(InUse(page)), decide(page))
    }

    @Test
    fun theTaskOnTopBeforeTheActionShowingAgainIsNothing() {
        // Once the app that came up was moved away, the one under it shows again.
        assertEquals(emptyList<SpillJudge.Verdict>(), decide(spill.copy(taskId = 3, from = SpillJudge.MAIN)))
    }

    @Test
    fun eachTaskHasOneVerdictItsLastInTheOrderTheyCame() {
        val chooser = spill.copy(taskId = 8, packageName = "android", at = since + 300)
        val first = spill.copy(taskId = 7, at = since + 200)
        val again = spill.copy(taskId = 7, at = since + 600, sameTask = true, from = SpillJudge.MAIN)
        val ignored = spill.copy(taskId = 8, packageName = OWN, at = since + 700)

        assertEquals(listOf(PullBack(chooser), PullBack(again)), decide(again, ignored, first, chooser))
    }

    @Test
    fun clicksLongClicksAndTouchesAreTheUsersHand() {
        assertTrue(SpillJudge.isUserTap(AccessibilityEvent.TYPE_VIEW_CLICKED))
        assertTrue(SpillJudge.isUserTap(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED))
        assertTrue(SpillJudge.isUserTap(AccessibilityEvent.TYPE_TOUCH_INTERACTION_START))
        assertFalse(SpillJudge.isUserTap(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        assertFalse(SpillJudge.isUserTap(AccessibilityEvent.TYPE_TOUCH_INTERACTION_END))
    }

    private companion object {
        const val AGENT = 12
        const val CHAT = "com.chat"
        const val HOME = "com.home"
        const val OTHER = "com.other"
        const val OWN = "dev.phoneagent"
        const val SETTINGS = "com.android.settings"
    }
}
