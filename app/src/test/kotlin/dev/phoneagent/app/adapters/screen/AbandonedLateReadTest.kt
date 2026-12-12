package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog
import kotlin.time.Duration.Companion.seconds

private const val PKG = "com.example.settings"

/** The default late-read deadline of [ScreenTimings]. */
private const val DEADLINE_MS = 12_000L

/** How long the blocked call of the extra read takes, well past the deadline. */
private const val BLOCKED_MS = 15_000L

/** By when a tap with nothing blocked has returned, on the virtual clock: well past its [DEADLINE_MS]. */
private const val TAP_WITHIN_MS = 30_000L

/**
 * The extra read after a tap is made off the action: when one of its blocking accessibility calls
 * does not return (here a window query that takes [BLOCKED_MS], the virtual clock moving on while
 * it blocks), the tap still ends at its deadline with its first read back, and the read given up
 * registers nothing when the call returns at last. While it has not ended, the port's next read
 * waits for it; a stop or the port's closing does not wait for it either.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class AbandonedLateReadTest {
    private val host = FakeHost()
    private val close = button("Close", Rect(0, 200, 1000, 300), PKG)
    private var clicks = 0

    /** Blocked calls still to make: the next window query after a click's windows change blocks. */
    private var blocks = 1

    /** Completed once the blocked call returned (or threw). */
    private val returned = CompletableDeferred<Unit>()

    /** What the blocked call does once the time passed: return, or throw. */
    private var afterBlock: () -> Unit = {}

    /** Whether the blocked call returned (or threw). */
    private var unblocked = false

    /** With [blocks] left, the next activity lookup blocks instead of the next window query. */
    private var blockActivity = false

    /** What the blocked activity lookup answers once it returns. */
    private var blockedIsActivity = true

    /** With [blocks] left, the next picker lookup blocks instead of the next window query. */
    private var blockPickers = false

    /** The next picker lookup blocks ([blockPickers]). */
    private var pickersArmed = false

    /** How many window queries were made while the blocked call had not returned. */
    private var queriedWhileBlocked = 0

    /** The blocking calls made by the port after the blocked call returned, in order. */
    private val callsAfter = mutableListOf<String>()

    /** Counts the calls made after the blocked one returned; [blockActivity], [blockPickers] block one lookup. */
    private val system =
        object : ScreenSystem by TestSystem() {
            override fun locked(): Boolean {
                if (unblocked) callsAfter += "locked"
                return false
            }

            override fun pickerPackages(): Set<String> {
                if (unblocked) callsAfter += "pickers"
                if (pickersArmed) {
                    pickersArmed = false
                    block()
                }
                return emptySet()
            }

            override fun isActivity(
                packageName: String,
                className: String,
            ): Boolean {
                if (unblocked) callsAfter += "isActivity"
                if (armed) {
                    armed = false
                    block()
                    return blockedIsActivity
                }
                return true
            }
        }

    /** The next activity lookup blocks ([blockActivity]). */
    private var armed = false

    /** Blocks the call it is made in, as [TestScope.blocked] does; set by the cell. */
    private var block: () -> Unit = {}

    init {
        host.show(close, pkg = PKG)
        ShadowLog.clear()
    }

    /**
     * Each click sends its own event at once and a windows change 500 ms later; after the first
     * [blocks] of these changes, the next window query blocks for [BLOCKED_MS].
     */
    private fun TestScope.clicksSend() {
        close.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                clicks++
                launch {
                    host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_VIEW_CLICKED, PKG, null, 1))
                    delay(500)
                    if (blocks-- > 0) {
                        block = { blocked() }
                        when {
                            blockActivity -> armed = true
                            blockPickers -> pickersArmed = true
                            else -> host.onWindows = { blocked() }
                        }
                    }
                    host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 1))
                }
            }
            true
        }
    }

    private fun TestScope.blocked() {
        host.onWindows = { if (unblocked) callsAfter += "windowsOn" else queriedWhileBlocked++ }
        try {
            testScheduler.advanceTimeBy(BLOCKED_MS)
            unblocked = true
            afterBlock()
        } finally {
            returned.complete(Unit)
        }
    }

    private suspend fun TestScope.screen(): Pair<AndroidScreen, ScreenSnapshot> {
        clicksSend()
        val port = mainPort(host, system)
        return port to port.snapshot()
    }

    private suspend fun AndroidScreen.tapClose(on: ScreenSnapshot): ActionOutcome =
        act(UiAction.Tap(Target.Ref(on.elements.single { it.name == "Close" }.ref)), on.id, judged = on.id)

    private fun lateWaitLogs(): List<String> =
        ShadowLog
            .getLogsForTag(AndroidScreen.TAG)
            .map { it.msg }
            .filter { it.startsWith("late wait") }

    @Test
    fun aBlockedCallInTheExtraReadDoesNotHoldTheTapPastItsDeadline() =
        runTest(timeout = 10.seconds) {
            val (port, top) = screen()
            val start = currentTime

            val outcome = port.tapClose(top)
            val endedAt = currentTime - start

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(ActionOutcome.Effect.NO_CHANGE, outcome.effect)
            assertEquals("the first read back", SnapshotId("s3"), outcome.after?.id)
            assertEquals("the deadline, not the blocked call", DEADLINE_MS, endedAt)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
            assertFalse("still blocked", returned.isCompleted)
            assertEquals(1, clicks)
            assertEquals(0, host.flow.subscriptionCount.value)
            assertEquals(
                listOf("late wait: a window changed, then the deadline passed before the second read; s3 returned"),
                lateWaitLogs(),
            )
            withTimeout(BLOCKED_MS) { returned.await() }
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
            assertEquals("no id taken by the read given up", SnapshotId("s4"), port.snapshot().id)
        }

    @Test
    fun theNextTapWaitsForAReadGivenUpToEndThenReadsLateAsUsual() =
        runTest(timeout = 10.seconds) {
            val (port, top) = screen()
            val first = port.tapClose(top)
            assertFalse("still blocked", returned.isCompleted)

            val second = port.tapClose(requireNotNull(first.after))

            assertTrue("the read given up ended first", returned.isCompleted)
            assertEquals("no window query of the next tap while it was blocked", 0, queriedWhileBlocked)
            assertEquals(
                "its place is back once it ended",
                "late wait: a window changed; the second read ${second.after?.id} returned",
                lateWaitLogs().last(),
            )
            // s4 is the read the second tap was judged again on, s5 its first read back.
            assertEquals("no id taken by the read given up", SnapshotId("s6"), second.after?.id)
            assertEquals(2, clicks)
        }

    @Test
    fun aReadGivenUpThatFailsGivesItsPlaceBackAndThrowsNowhere() =
        runTest(timeout = 10.seconds) {
            afterBlock = { throw ScreenUnavailableException("the accessibility service is not connected") }
            val (port, top) = screen()
            val first = port.tapClose(top)
            assertEquals(SnapshotId("s3"), first.after?.id)

            withTimeout(BLOCKED_MS) { returned.await() }
            // Its place kept, the next tap would wait for it for good: it fails here, not on the cell's limit.
            val tapped = withTimeoutOrNull(TAP_WITHIN_MS) { port.tapClose(requireNotNull(first.after)) }
            assertNotNull("its place is back", tapped)
            val second = requireNotNull(tapped)

            assertEquals(
                "late wait: a window changed; the second read ${second.after?.id} returned",
                lateWaitLogs().last(),
            )
            assertEquals(SnapshotId("s6"), second.after?.id)
            assertEquals(2, clicks)
        }

    @Test
    fun closingThePortWhileAReadGivenUpIsBlockedEndsItsReads() =
        runTest(timeout = 10.seconds) {
            val (port, top) = screen()
            val first = port.tapClose(top)
            assertFalse("still blocked", returned.isCompleted)

            port.close()

            withTimeout(BLOCKED_MS) { returned.await() }
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
            val second = port.tapClose(requireNotNull(first.after))
            assertEquals(SnapshotId("s5"), second.after?.id)
            assertEquals("late wait skipped: the port is closed; s5 returned", lateWaitLogs().last())
        }

    @Test
    fun aStopWhileTheExtraReadIsBlockedEndsTheTapAtOnce() =
        runTest(timeout = 10.seconds) {
            val (port, top) = screen()
            val start = currentTime

            val outcome = withTimeoutOrNull(8_000) { port.tapClose(top) }
            val stoppedAt = currentTime - start

            assertNull(outcome)
            assertEquals("the stop, not the blocked call", 8_000L, stoppedAt)
            assertFalse("still blocked", returned.isCompleted)
            assertEquals(1, clicks)
            assertEquals(0, host.flow.subscriptionCount.value)
            assertTrue("no late outcome logged: ${lateWaitLogs()}", lateWaitLogs().isEmpty())
            withTimeout(BLOCKED_MS) { returned.await() }
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
            assertNotNull(port.deviceChecks.topWindowOf(SnapshotId("s1")))
        }

    @Test
    fun aReadGivenUpMakesNoMoreCallsOnceItsBlockedCallReturns() =
        runTest(timeout = 10.seconds) {
            val (port, top) = screen()
            val outcome = port.tapClose(top)
            assertEquals(SnapshotId("s3"), outcome.after?.id)

            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()

            assertEquals("calls after the blocked one", emptyList<String>(), callsAfter)
        }

    @Test
    fun aReadGivenUpBlockedInItsActivityLookupMakesNoMoreCallsOnceItReturns() =
        runTest(timeout = 10.seconds) {
            blockActivity = true
            host.windowStates =
                listOf(A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, PKG, "$PKG.MainActivity", 1))
            val (port, top) = screen()
            val start = currentTime
            val outcome = port.tapClose(top)
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals(DEADLINE_MS, currentTime - start)

            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()

            assertEquals("calls after the blocked one", emptyList<String>(), callsAfter)
        }

    @Test
    fun aReadGivenUpBlockedInAnActivityLookupThatFoundNoneLooksUpNoOtherOnceItReturns() =
        runTest(timeout = 10.seconds) {
            blockActivity = true
            blockedIsActivity = false
            // The newest event, a dialog's, is looked up first; the activity under it would be next.
            host.windowStates =
                listOf(
                    A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, PKG, "$PKG.Dialog", 1),
                    A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, PKG, "$PKG.MainActivity", 1),
                )
            val (port, top) = screen()
            val outcome = port.tapClose(top)
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)

            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()

            assertEquals("calls after the blocked one", emptyList<String>(), callsAfter)
        }

    @Test
    fun aReadGivenUpBlockedInItsPickerLookupDoesNotAskWhetherTheDeviceIsLockedOnceItReturns() =
        runTest(timeout = 10.seconds) {
            blockPickers = true
            val (port, top) = screen()
            val outcome = port.tapClose(top)
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)

            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()

            assertEquals("calls after the blocked one", emptyList<String>(), callsAfter)
        }

    @Test
    fun aReadGivenUpBlockedInItsSecureWindowsCaptureMakesNoMoreCallsOnceItReturns() =
        runTest(timeout = 10.seconds) {
            blocks = 0
            host.windowStates =
                listOf(A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, PKG, "$PKG.MainActivity", 1))
            host.takeWindowShot = { Screenshot.Secure }
            clicksSend()
            val port = mainPort(host, system)
            assertNull(port.frame())
            val top = port.snapshot()
            var shots = 0
            // The tap's read back captures the window marked secure again; the extra read's
            // capture of it blocks.
            host.takeWindowShot = {
                if (++shots == 2) blocked()
                Screenshot.Secure
            }

            val outcome = port.tapClose(top)
            assertEquals(SnapshotId("s3"), outcome.after?.id)

            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()

            assertEquals(2, shots)
            assertEquals("calls after the blocked one", emptyList<String>(), callsAfter)
        }

    @Test
    fun aReadGivenUpOnAPortClosedMeanwhileMakesNoMoreCallsOnceItsBlockedCallReturns() =
        runTest(timeout = 10.seconds) {
            val (port, top) = screen()
            port.tapClose(top)
            port.close()

            withTimeout(BLOCKED_MS) { returned.await() }
            testScheduler.advanceUntilIdle()

            assertEquals("calls after the blocked one", emptyList<String>(), callsAfter)
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
        }
}
