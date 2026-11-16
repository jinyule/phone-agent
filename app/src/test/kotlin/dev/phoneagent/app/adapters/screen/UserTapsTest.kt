package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.adapters.screen.SpillJudge.Tap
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

    @Test
    fun thisAppStartingAnotherAppForTheUserIsKeptAsTheUsersHand() {
        taps.recordUntil(5_000)

        taps.ownLaunch(1_000)

        assertEquals(listOf(Tap(1_000, OWN)), taps.recent())
    }

    @Test
    fun aStartForTheUserAfterTheEndAWatchAskedForIsNotKept() {
        taps.recordUntil(5_000)

        taps.ownLaunch(5_001)

        assertEquals(emptyList<Tap>(), taps.recent())
    }

    @Test
    fun aStartForTheUserThatFailedIsRevoked() {
        taps.recordUntil(5_000)
        taps.ownLaunch(1_000)

        taps.revokeOwnLaunch(1_000)

        assertEquals(emptyList<Tap>(), taps.recent())
    }

    @Test
    fun revokingAStartForTheUserLeavesTheUsersTaps() {
        taps.recordUntil(5_000)
        taps.offer(event(at = 1_000))
        taps.offer(event(AccessibilityEvent.TYPE_TOUCH_INTERACTION_START, pkg = OWN, at = 1_500))
        taps.ownLaunch(1_500)

        taps.revokeOwnLaunch(1_500)

        assertEquals(listOf(Tap(1_000, CHAT), Tap(1_500, OWN)), taps.recent())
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
    }
}
