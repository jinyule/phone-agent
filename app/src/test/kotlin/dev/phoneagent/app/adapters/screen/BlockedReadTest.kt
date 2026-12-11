package dev.phoneagent.app.adapters.screen

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

private const val PKG = "com.example.settings"

/** How long a blocked call takes: well past the caller's wait. */
private const val BLOCKED_MS = 15_000L

/** How long the caller waits for the port's call. */
private const val CALLER_MS = 2_000L

/**
 * How long the caller waits for a call blocked in its read back: past the settle before it (with
 * no events, the whole [ScreenTimings.settleCapMs]).
 */
private const val READ_BACK_CALLER_MS = 6_000L

/** How long the blocked capture takes: past the caller's wait, within the capture's own. */
private const val BLOCKED_SHOT_MS = 5_000L

/**
 * Every read of the display is made off the call that asked for it: when one of its blocking
 * accessibility calls does not return (a window query or a capture that takes long, the virtual
 * clock moving on while it blocks), the call ends as soon as its caller stops waiting (here a
 * timeout, as a tool's budget, a stop or the runtime's re-check of the screen stop it), and the
 * read given up registers nothing once the call returns at last: no snapshot, no screen id, no ref
 * carried, no secure mark changed. The port's next read waits for it to end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class BlockedReadTest {
    private val host = FakeHost()
    private val close = button("Close", Rect(0, 200, 1000, 300), PKG)
    private val next = button("Next", Rect(0, 400, 1000, 500), PKG)

    /** Completed once the blocked call returned. */
    private val returned = CompletableDeferred<Unit>()

    /** For each window query, whether the blocked call had returned by then. */
    private val queriedAfterReturn = mutableListOf<Boolean>()

    /** How many window queries are still to come before the one that blocks; negative: none blocks. */
    private var windowQueriesBeforeBlock = -1

    /** How many times an app was started. */
    private var starts = 0

    private val system =
        object : ScreenSystem by TestSystem() {
            override fun start(
                intent: Intent,
                displayId: Int,
                cold: Boolean,
            ): StartResult {
                starts++
                return StartResult.Started
            }
        }

    init {
        host.show(close, pkg = PKG)
    }

    /** The window query [count] queries from now blocks for [BLOCKED_MS]; 0 is the next one. */
    private fun TestScope.blockWindowQuery(count: Int = 0) {
        windowQueriesBeforeBlock = count
        host.onWindows = {
            queriedAfterReturn += returned.isCompleted
            when {
                windowQueriesBeforeBlock == 0 -> {
                    windowQueriesBeforeBlock = -1
                    blocked(BLOCKED_MS)
                }

                windowQueriesBeforeBlock > 0 -> {
                    windowQueriesBeforeBlock--
                }
            }
        }
    }

    private fun TestScope.blocked(ms: Long) {
        try {
            testScheduler.advanceTimeBy(ms)
        } finally {
            returned.complete(Unit)
        }
    }

    private suspend fun awaitReturned() {
        withTimeout(BLOCKED_MS) { returned.await() }
    }

    private suspend fun AndroidScreen.tapClose(on: ScreenSnapshot) =
        act(UiAction.Tap(Target.Ref(on.elements.single { it.name == "Close" }.ref)), on.id, judged = on.id)

    @Test
    fun aSnapshotBlockedInAWindowQueryEndsWhenItsCallerStopsWaiting() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host, system)
            assertEquals(SnapshotId("s1"), port.snapshot().id)
            blockWindowQuery()
            val start = currentTime

            val read = withTimeoutOrNull(CALLER_MS) { port.snapshot() }

            assertNull(read)
            assertEquals("the caller's wait, not the blocked call", CALLER_MS, currentTime - start)
            assertFalse("still blocked", returned.isCompleted)
            awaitReturned()
            assertEquals("no id taken by the read given up", SnapshotId("s2"), port.snapshot().id)
        }

    @Test
    fun aReadGivenUpRegistersNothingOnceItsCaptureComesBack() =
        runTest(timeout = 10.seconds) {
            // The window is marked secure and the first screen says so.
            host.takeWindowShot = { Screenshot.Secure }
            val port = mainPort(host, system)
            // Another port reads the same screens, but for the read given up.
            val control = mainPort(host, system)
            assertNull(port.frame())
            assertNull(control.frame())
            val first = port.snapshot()
            control.snapshot()
            assertTrue(ScreenFlag.SECURE in first.flags)
            assertEquals(listOf("Close"), first.elements.map { it.name })
            // The next read finds a new element, and its capture of the marked window, which comes
            // back after the caller stopped waiting (within the capture's own wait), finds the
            // window can be captured: what a read registered would carry and mark.
            host.show(close, next, pkg = PKG)
            host.takeWindowShot = {
                blocked(BLOCKED_SHOT_MS)
                Screenshot.Captured(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888))
            }
            val start = currentTime

            val read = withTimeoutOrNull(CALLER_MS) { port.snapshot() }

            assertNull(read)
            assertEquals("the caller's wait, not the blocked capture", CALLER_MS, currentTime - start)
            awaitReturned()
            // The next capture tells nothing, so the mark stays as it was.
            host.takeWindowShot = { null }
            val after = port.snapshot()
            val expected = control.snapshot()
            assertEquals("no id taken by the read given up", SnapshotId("s2"), after.id)
            assertEquals(listOf("Close", "Next"), after.elements.map { it.name })
            assertEquals(
                "refs carried from the first screen alone",
                expected.elements.map { it.ref },
                after.elements.map { it.ref },
            )
            assertTrue("the mark is as the first screen left it", ScreenFlag.SECURE in after.flags)
        }

    @Test
    fun theNextReadWaitsForOneGivenUpToEnd() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host, system)
            port.snapshot()
            blockWindowQuery()
            assertNull(withTimeoutOrNull(CALLER_MS) { port.snapshot() })
            assertFalse("still blocked", returned.isCompleted)
            queriedAfterReturn.clear()
            val start = currentTime

            val after = port.snapshot()

            assertTrue(returned.isCompleted)
            assertEquals("its window queries came once the blocked one returned", listOf(true), queriedAfterReturn)
            assertEquals(SnapshotId("s2"), after.id)
            assertEquals("waited for the blocked call", BLOCKED_MS - CALLER_MS, currentTime - start)
        }

    @Test
    fun anActionBlockedInItsReadBeforeTheActionEndsWhenItsCallerStopsWaiting() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host, system)
            val top = port.snapshot()
            blockWindowQuery()
            val start = currentTime

            val outcome = withTimeoutOrNull(CALLER_MS) { port.tapClose(top) }

            assertNull(outcome)
            assertEquals("the caller's wait, not the blocked call", CALLER_MS, currentTime - start)
            assertFalse("nothing clicked", close.clicked)
            awaitReturned()
            assertFalse("nothing clicked once it returned", close.clicked)
            assertEquals("the read before the action is not registered", SnapshotId("s2"), port.snapshot().id)
        }

    @Test
    fun anActionBlockedInItsReadBackEndsWhenItsCallerStopsWaiting() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host, system)
            val top = port.snapshot()
            close.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_CLICK) blockWindowQuery()
                true
            }
            val start = currentTime

            val outcome = withTimeoutOrNull(READ_BACK_CALLER_MS) { port.tapClose(top) }

            assertNull(outcome)
            assertEquals("the caller's wait, not the blocked call", READ_BACK_CALLER_MS, currentTime - start)
            assertEquals(1, close.log.ids.count { it == AccessibilityNodeInfo.ACTION_CLICK })
            awaitReturned()
            // s2 is the read the tap was judged again on; the read back given up takes no id.
            assertEquals("the read back is not registered", SnapshotId("s3"), port.snapshot().id)
        }

    @Test
    fun aLaunchBlockedInItsReadBeforeTheStartEndsWhenItsCallerStopsWaiting() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host, system)
            port.snapshot()
            blockWindowQuery()
            val start = currentTime

            val outcome = withTimeoutOrNull(CALLER_MS) { port.launch(LaunchTarget.App(PKG)) }

            assertNull(outcome)
            assertEquals("the caller's wait, not the blocked call", CALLER_MS, currentTime - start)
            awaitReturned()
            assertEquals("not started", 0, starts)
            assertEquals(SnapshotId("s2"), port.snapshot().id)
        }

    @Test
    fun aLaunchBlockedInItsReadBackEndsWhenItsCallerStopsWaiting() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host, system)
            port.snapshot()
            // The read before the start, the look whether the app is on top, then the read back.
            blockWindowQuery(count = 2)
            val start = currentTime

            val outcome = withTimeoutOrNull(READ_BACK_CALLER_MS) { port.launch(LaunchTarget.App(PKG)) }

            assertNull(outcome)
            assertEquals(1, starts)
            assertEquals("the caller's wait, not the blocked call", READ_BACK_CALLER_MS, currentTime - start)
            awaitReturned()
            assertEquals("the read back is not registered", SnapshotId("s2"), port.snapshot().id)
        }

    @Test
    fun aFrameBlockedInItsLookAtTheWindowsEndsWhenItsCallerStopsWaiting() =
        runTest(timeout = 10.seconds) {
            host.takeWindowShot = { Screenshot.Secure }
            val port = mainPort(host, system)
            blockWindowQuery()
            val start = currentTime

            val frame = withTimeoutOrNull(CALLER_MS) { port.frame() }

            assertNull(frame)
            assertEquals("the caller's wait, not the blocked call", CALLER_MS, currentTime - start)
            awaitReturned()
            assertEquals("no window captured by the look given up", emptyList<Int>(), host.windowShots)
            assertNull("the next frame looks at the top window", port.frame())
            assertEquals(listOf(1), host.windowShots)
        }
}
