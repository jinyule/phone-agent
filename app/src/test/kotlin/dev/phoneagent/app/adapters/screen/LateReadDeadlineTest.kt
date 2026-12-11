package dev.phoneagent.app.adapters.screen

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tools.ToolsConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
import org.robolectric.shadows.ShadowLog
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

private const val PKG = "com.example.settings"

/** The default late-read deadline of [ScreenTimings], as a literal so the default is pinned too. */
private const val DEADLINE_MS = 12_000L

/**
 * The late wait after a tap that changed nothing, its second settle and its extra read end by
 * [ScreenTimings.lateDeadlineMs] after the action started: a read back that is slow (the secure
 * window's capture) does not turn a tap that was made into a tool timeout. The first read back,
 * with its marks, is what such a tap reports. A stop from outside still ends the action.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LateReadDeadlineTest {
    private val host = FakeHost()
    private val close = button("Close", Rect(0, 200, 1000, 300), PKG)
    private var clicks = 0
    private lateinit var script: Job

    init {
        host.show(close, pkg = PKG)
        ShadowLog.clear()
    }

    /** A click sends its own event at once and, with [windowChange], a windows change 500 ms later. */
    private fun TestScope.clicksSend(windowChange: Boolean) {
        close.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                clicks++
                script =
                    launch {
                        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_VIEW_CLICKED, PKG, null, 1))
                        if (windowChange) {
                            delay(500)
                            host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 1))
                        }
                    }
            }
            true
        }
    }

    /**
     * A port whose top window is marked secure; from then on each capture of the window answers
     * after the matching entry of [captureMs] (the last one for the rest), and one that takes longer
     * than [ScreenTimings.screenshotWaitMs] is given up. Returns the port and the screen to tap on.
     */
    private suspend fun TestScope.secureScreen(vararg captureMs: Long): Pair<AndroidScreen, ScreenSnapshot> {
        host.takeWindowShot = { Screenshot.Secure }
        val port = mainPort(host)
        assertNull(port.frame())
        val top = port.snapshot()
        var capture = 0
        host.takeWindowShot = {
            delay(captureMs[minOf(capture++, captureMs.lastIndex)])
            Screenshot.Secure
        }
        clicksSend(windowChange = true)
        return port to top
    }

    /** The one line the port logged about its late wait. */
    private fun lateWaitLog(): String =
        ShadowLog
            .getLogsForTag(AndroidScreen.TAG)
            .map { it.msg }
            .single { it.startsWith("late wait") }

    private suspend fun AndroidScreen.tapClose(on: ScreenSnapshot): ActionOutcome =
        act(UiAction.Tap(Target.Ref(on.elements.single { it.name == "Close" }.ref)), on.id, judged = on.id)

    @Test
    fun aSlowFirstReadLeavesNoTimeForTheLateWaitAndIsWhatTheTapReports() =
        runTest(timeout = 10.seconds) {
            val slow = ScreenTimings().screenshotWaitMs + 1
            val (port, top) = secureScreen(slow)
            val captures = host.windowShots.size
            val start = currentTime

            val outcome = withTimeoutOrNull(ToolsConfig().actionTimeoutMs) { port.tapClose(top) }

            assertEquals("tool budget kept", ActionOutcome.Status.Ok, outcome?.status)
            assertEquals(ActionOutcome.Effect.NO_CHANGE, outcome?.effect)
            assertEquals("the first read back", SnapshotId("s3"), outcome?.after?.id)
            assertTrue(outcome?.after?.flags.toString(), ScreenFlag.SECURE in outcome?.after?.flags.orEmpty())
            assertEquals("settle, then one read back", 10_300L, currentTime - start)
            assertEquals(1, host.windowShots.size - captures)
            assertEquals(1, clicks)
            assertEquals(
                "late wait skipped: 1700 ms left, the read back took 10000 ms; s3 returned",
                lateWaitLog(),
            )
            assertEquals("no wait, nothing to note", emptySet<OutcomeNote>(), outcome?.notes)
            withTimeout(1_000) { script.join() }
        }

    @Test
    fun anExtraReadStillRunningAtTheDeadlineIsCancelledAndTheFirstReadReported() =
        runTest(timeout = 10.seconds) {
            // The first read back ends 5.3 s in, early enough for one more; the second capture hangs.
            val (port, top) = secureScreen(5_000, ScreenTimings().screenshotWaitMs + 1)
            val captures = host.windowShots.size
            val start = currentTime

            val outcome = port.tapClose(top)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(ActionOutcome.Effect.NO_CHANGE, outcome.effect)
            assertEquals("the first read back", SnapshotId("s3"), outcome.after?.id)
            assertTrue(outcome.after?.flags.toString(), ScreenFlag.SECURE in outcome.after?.flags.orEmpty())
            assertEquals("the deadline, from the action's start", DEADLINE_MS, currentTime - start)
            assertEquals("the first read back and the cancelled one", 2, host.windowShots.size - captures)
            assertEquals(1, clicks)
            assertEquals(0, host.flow.subscriptionCount.value)
            assertEquals(
                "late wait: a window changed, then the deadline passed before the second read; s3 returned",
                lateWaitLog(),
            )
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
            val next = port.snapshot()
            assertEquals("the read given up took no id", SnapshotId("s4"), next.id)
            assertTrue("its cancelled capture left the mark", ScreenFlag.SECURE in next.flags)
        }

    @Test
    fun aDeadlineReachedWhileWaitingForAWindowEndsTheWait() =
        runTest(timeout = 10.seconds) {
            clicksSend(windowChange = false)
            val port = mainPort(host, timings = ScreenTimings(lateDeadlineMs = 1_000))
            val top = port.snapshot()
            val start = currentTime

            val outcome = port.tapClose(top)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals("the deadline, before the 2 s wait for a window ends", 1_000L, currentTime - start)
            assertEquals("late wait: the deadline passed first; s3 returned", lateWaitLog())
            assertEquals("no window came", emptySet<OutcomeNote>(), outcome.notes)
        }

    @Test
    fun aWindowThatCameButDidNotSettleByTheDeadlineIsNoted() =
        runTest(timeout = 10.seconds) {
            // The click settles 300 ms in; the window change 500 ms in would settle 800 ms in.
            clicksSend(windowChange = true)
            val port = mainPort(host, timings = ScreenTimings(lateDeadlineMs = 700))
            val top = port.snapshot()
            val start = currentTime

            val outcome = port.tapClose(top)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(ActionOutcome.Effect.NO_CHANGE, outcome.effect)
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
            assertEquals(700L, currentTime - start)
            assertEquals(
                "late wait: a window changed, then the deadline passed before the second read; s3 returned",
                lateWaitLog(),
            )
            withTimeout(1_000) { script.join() }
        }

    @Test
    fun aStopDuringTheExtraReadEndsTheActionWithoutAResult() =
        runTest(timeout = 10.seconds) {
            val (port, top) = secureScreen(5_000, ScreenTimings().screenshotWaitMs + 1)
            val start = currentTime

            val outcome = withTimeoutOrNull(11_000) { port.tapClose(top) }

            assertNull(outcome)
            assertEquals(11_000L, currentTime - start)
            assertEquals(1, clicks)
            assertEquals(0, host.flow.subscriptionCount.value)
        }

    @Test
    fun aStopDuringTheLateWaitEndsTheActionAndItsWatch() =
        runTest(timeout = 10.seconds) {
            clicksSend(windowChange = false)
            val port = mainPort(host)
            val top = port.snapshot()

            val outcome = withTimeoutOrNull(700) { port.tapClose(top) }

            assertNull(outcome)
            assertEquals(700L, currentTime)
            assertEquals(1, clicks)
            assertEquals(0, host.flow.subscriptionCount.value)
            assertTrue(script.isCompleted)
        }

    /**
     * A secure port whose read back after the tap captures the window at once, and whose extra
     * read's capture blocks in the request itself for 15 s (the virtual clock moving on while it
     * blocks) and then gets the window: had it been taken, the window would no longer be secure.
     * Captures after it tell nothing, so the next snapshot is secure only by the mark kept.
     */
    private suspend fun TestScope.blockedRequest(): Triple<AndroidScreen, ScreenSnapshot, CompletableDeferred<Unit>> {
        val (port, top) = secureScreen(0)
        val returned = CompletableDeferred<Unit>()
        var shots = 0
        host.takeWindowShot = {
            when (++shots) {
                1 -> {
                    Screenshot.Secure
                }

                2 -> {
                    testScheduler.advanceTimeBy(15_000)
                    returned.complete(Unit)
                    Screenshot.Captured(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
                }

                else -> {
                    null
                }
            }
        }
        return Triple(port, top, returned)
    }

    @Test
    fun aBlockedScreenshotRequestInTheExtraReadEndsAtTheDeadline() =
        runTest(timeout = 10.seconds) {
            val (port, top, returned) = blockedRequest()
            val start = currentTime

            val outcome = port.tapClose(top)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals("the deadline, not the blocked request", DEADLINE_MS, currentTime - start)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
            assertFalse("still blocked", returned.isCompleted)
            withTimeout(15_000) { returned.await() }
            testScheduler.advanceUntilIdle()
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
            val next = port.snapshot()
            assertEquals("no id taken by the read given up", SnapshotId("s4"), next.id)
            assertTrue("the mark is as it was", ScreenFlag.SECURE in next.flags)
        }

    @Test
    fun aStopWhileTheExtraReadsScreenshotRequestIsBlockedEndsTheTapAtOnce() =
        runTest(timeout = 10.seconds) {
            val (port, top, returned) = blockedRequest()
            val start = currentTime

            val outcome = withTimeoutOrNull(8_000) { port.tapClose(top) }

            assertNull(outcome)
            assertEquals("the stop, not the blocked request", 8_000L, currentTime - start)
            assertFalse("still blocked", returned.isCompleted)
            withTimeout(15_000) { returned.await() }
            testScheduler.advanceUntilIdle()
            assertNull("the read given up is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
            val next = port.snapshot()
            assertEquals("no id taken by the read given up", SnapshotId("s4"), next.id)
            assertTrue("the mark is as it was", ScreenFlag.SECURE in next.flags)
        }

    /**
     * The extra read is taken whole or not at all: it is the tap's screen, or it left no snapshot
     * (the next one is s4) and the tap notes the read as unfinished.
     */
    private suspend fun assertTakenWholeOrNotAtAll(
        port: AndroidScreen,
        outcome: ActionOutcome,
    ) {
        if (outcome.after?.id == SnapshotId("s4")) {
            assertEquals("the second read, taken", emptySet<OutcomeNote>(), outcome.notes)
            assertEquals("late wait: a window changed; the second read s4 returned", lateWaitLog())
        } else {
            assertEquals(SnapshotId("s3"), outcome.after?.id)
            assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), outcome.notes)
            assertNull("a read not returned is not registered", port.deviceChecks.topWindowOf(SnapshotId("s4")))
            assertEquals("nor takes an id", SnapshotId("s4"), port.snapshot().id)
        }
    }

    @Test
    fun theDeadlinePassingWhileTheExtraReadIsRegisteredLeavesItWholeOrUntaken() =
        runTest(timeout = 10.seconds) {
            var n = 0
            val ids: () -> SnapshotId = {
                n++
                // The fourth id is the extra read's: the deadline passes while it is taken.
                if (n == 4) testScheduler.advanceTimeBy(DEADLINE_MS)
                SnapshotId("s$n")
            }
            clicksSend(windowChange = true)
            val port =
                AndroidScreen(
                    surface = SurfaceRef(0, SurfaceKind.MAIN),
                    connection = { host },
                    system = TestSystem(),
                    analyzer = RefDiffAnalyzer(),
                    options =
                        AndroidScreen.Options(
                            snapshotIds = ids,
                            io = StandardTestDispatcher(testScheduler),
                            clock = testScheduler.timeSource,
                        ),
                )
            val top = port.snapshot()

            val outcome = port.tapClose(top)

            assertEquals(4, n)
            assertTakenWholeOrNotAtAll(port, outcome)
        }

    @Test
    fun theDeadlinePassingWhileTheExtraReadIsJudgedLeavesItWholeOrUntaken() =
        runTest(timeout = 10.seconds) {
            val delegate = RefDiffAnalyzer()
            var judged = 0
            val analyzer =
                object : SnapshotAnalyzer by delegate {
                    override fun quality(
                        elements: List<UiElement>,
                        surface: SurfaceRef,
                        flags: Set<ScreenFlag>,
                    ): TreeQuality {
                        // The fourth is the extra read's: the deadline passes while it is judged.
                        if (++judged == 4) testScheduler.advanceTimeBy(DEADLINE_MS)
                        return delegate.quality(elements, surface, flags)
                    }
                }
            clicksSend(windowChange = true)
            val port = mainPort(host, analyzer = analyzer)
            val top = port.snapshot()

            val outcome = port.tapClose(top)

            assertEquals(4, judged)
            assertTakenWholeOrNotAtAll(port, outcome)
        }

    @Test
    fun aTapsReadBackOfAWindowMarkedSecureTakesTheActivityOfWhenItsTreeWasRead() =
        runTest(timeout = 10.seconds) {
            fun state(activity: String) =
                A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, PKG, "$PKG.$activity", 1)
            host.windowStates = listOf(state("BeforeActivity"))
            host.takeWindowShot = { Screenshot.Secure }
            val system =
                object : ScreenSystem by TestSystem() {
                    override fun isActivity(
                        packageName: String,
                        className: String,
                    ) = true
                }
            val port = mainPort(host, system, timings = ScreenTimings(lateWindowMs = 0))
            assertNull(port.frame())
            val top = port.snapshot()
            assertEquals("$PKG.BeforeActivity", top.activity)
            clicksSend(windowChange = false)
            // While the window is captured again, another activity of the app says it came up.
            host.takeWindowShot = {
                host.windowStates = listOf(state("LaterActivity")) + host.windowStates
                delay(1_000)
                Screenshot.Secure
            }

            val outcome = port.tapClose(top)

            assertEquals("the activity of the tree read", "$PKG.BeforeActivity", outcome.after?.activity)
        }

    @Test
    fun aCaptureBackAfterTheDeadlineIsDroppedThoughItsTimeoutHasNotFiredYet() =
        runTest(timeout = 10.seconds) {
            val port = mainPort(host)
            // The deadline's clock, apart from the timeout's: the capture comes back after the
            // deadline by this clock, before the timeout of the late phase had a turn to fire.
            val clock = TestTimeSource()
            val start = clock.markNow()
            val deadline = start + DEADLINE_MS.milliseconds
            val reads = IsolatedReads(StandardTestDispatcher(testScheduler))
            val first = port.snapshot()
            val read = ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
            val capture = Capture(GEOMETRY, read, activity = null, flags = emptySet(), recheck = null, rechecked = null)
            val baseline = Baseline(capture, SnapshotDetail.BRIEF, first.fingerprint, start)
            var registered = 0
            val steps =
                LateSteps(
                    read = { first },
                    awaitWindow = { onWindow ->
                        onWindow()
                        true
                    },
                    capture = {
                        clock += (DEADLINE_MS + 1).milliseconds
                        Capture(GEOMETRY, read, null, emptySet(), null, null)
                    },
                    register = {
                        registered++
                        first.copy(id = SnapshotId("s2"))
                    },
                )
            try {
                val after = lateRead(baseline, deadline, reads, steps)

                assertTrue("the deadline passed", deadline.hasPassedNow())
                assertEquals("a capture back after the deadline is not registered", 0, registered)
                assertEquals("the first read back", first.id, after.snapshot.id)
                assertEquals(setOf(OutcomeNote.LATE_READ_UNFINISHED), after.notes)
                assertEquals(
                    "late wait: a window changed, then the deadline passed before the second read; s1 returned",
                    lateWaitLog(),
                )
            } finally {
                reads.close()
                port.close()
            }
        }
}
