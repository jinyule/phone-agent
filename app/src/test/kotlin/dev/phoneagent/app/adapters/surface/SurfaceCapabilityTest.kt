@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.graphics.Rect
import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.ProbeReport
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.privileged.DisplayResult
import dev.phoneagent.privileged.ProbeKeys
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The capability of [HelperSurfaces] (WP14 design §5.1, C1; decisions "补充"): the Android version,
 * the helper, the accessibility service, and the probe ([SurfaceProber]) with its window check.
 */
@RunWith(AndroidJUnit4::class)
class SurfaceCapabilityTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")

    private fun TestScope.surfaces(): HelperSurfaces =
        helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))

    /** Connects [helper] and runs its probe. */
    private fun TestScope.connected(next: HelperCore = helper) {
        source.connect(next)
        runCurrent()
    }

    // Capability (C1)

    @Test
    fun beforeAndroid14ItIsTooOldAndNoHelperIsProbed() =
        runTest {
            device.sdk = 33
            source.helper = helper
            val surfaces = surfaces()

            assertEquals(
                unavailable(
                    SurfaceUnavailableReason.API_TOO_OLD,
                    "agent displays need Android 14 (API 34); this device runs API 33",
                ),
                surfaces.capability.value,
            )
            assertEquals(emptyList<String>(), helper.calls)
        }

    @Test
    fun withoutAHelperItIsNotReadyAndEachNewHelperIsProbedOnce() =
        runTest {
            val surfaces = surfaces()
            val notReady = surfaces.capability.value

            connected()
            val probed = surfaces.capability.value
            source.connect(helper)
            runCurrent()
            val again = FakeHelperCore(pid = 101)
            connected(again)

            assertEquals(
                unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, "the privileged helper is not connected"),
                notReady,
            )
            assertEquals(SurfaceCapability.Available(concurrentTasks = false), probed)
            assertEquals("probed once per helper", 1, helper.calls.count { it == "probe" })
            assertEquals(listOf("probe", "createDisplay 360x720@160", "releaseDisplay 11"), helper.calls)
            assertEquals(1, again.calls.count { it == "probe" })
            assertTrue("probe frames closed", device.queues.all { it.closed })
        }

    @Test
    fun aProbeThatDoesNotPassIsProbeFailedWithWhatFailed() =
        runTest {
            val surfaces = surfaces()
            val steps =
                listOf("ime" to "refused", ProbeKeys.Step.DISPLAY to ProbeKeys.RESULT_OK, "lock" to "unreadable")
            helper.probeReport = ProbeReport(false, steps)
            connected()
            val failed = surfaces.capability.value
            val silent = FakeHelperCore(pid = 101).apply { probeReport = ProbeReport(false, emptyList()) }
            connected(silent)
            val unexplained = surfaces.capability.value
            val gone = FakeHelperCore(pid = 102).apply { fail = "the helper is gone" }
            connected(gone)

            assertEquals(unavailable(SurfaceUnavailableReason.PROBE_FAILED, "ime: refused; lock: unreadable"), failed)
            assertEquals(probeFailed("the helper's probe did not pass"), unexplained)
            assertEquals(probeFailed("probe: the helper is gone"), surfaces.capability.value)
            assertEquals("no probe display after a failed probe", listOf("probe"), helper.calls)
        }

    @Test
    fun theProbeFailsWhenAccessibilityDoesNotSeeAWindowOnTheProbeDisplay() =
        runTest {
            val unseen = FakeHost().apply { showWindow = { ProbeOverlay.Shown {} } }
            val refused = FakeHost().apply { showWindow = { ProbeOverlay.Refused("BadTokenException: not trusted") } }
            // WP14 r1 B-S11: another app's window there (a Presentation) is not the probe's overlay.
            val presentation = FakeHost()
            presentation.showWindow = { displayId ->
                val root = node("android.widget.FrameLayout", Rect(0, 0, 360, 720))
                val app = window(root, id = 5, displayId = displayId)
                presentation.windows += displayId to listOf(app)
                ProbeOverlay.Shown {}
            }
            val noWindow =
                "accessibility: no window shows on a display the helper created within 2000 ms " +
                    "(this system may hide other displays from accessibility)"
            val cases =
                listOf(
                    refused to
                        "accessibility: the service could not put a window on the probe display within 2000 ms: " +
                        "BadTokenException: not trusted",
                    unseen to noWindow,
                    presentation to noWindow,
                )
            val surfaces = surfaces()
            val wrong = ArrayList<String>()
            for ((index, case) in cases.withIndex()) {
                device.host = case.first
                val probing = FakeHelperCore(pid = 200 + index)
                connected(probing)
                // The probe runs on the background scope, which advanceUntilIdle leaves alone.
                testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs + 1)
                runCurrent()
                val expected = unavailable(SurfaceUnavailableReason.PROBE_FAILED, case.second)
                if (surfaces.capability.value != expected) wrong += "${case.second}: ${surfaces.capability.value}"
                if (probing.released != listOf(11)) wrong += "${case.second}: released ${probing.released}"
            }

            assertEquals(emptyList<String>(), wrong)
            assertTrue("every probe display's frames closed", device.queues.all { it.closed })
        }

    @Test
    fun aProbeWindowRequestNeverAnsweredFailsTheProbeOnceTheWindowWaitIsOver() =
        runTest {
            // A service whose main thread is stuck: the first request counts too (WP14 r2 S3).
            device.host = StuckWindows()
            val surfaces = surfaces()
            val timedOut =
                probeFailed(
                    "accessibility: the service could not put a window on the probe display within 2000 ms: " +
                        "the probe window request timed out",
                )
            var failedAt = -1L
            backgroundScope.launch {
                surfaces.capability.first { it == timedOut }
                failedAt = testScheduler.currentTime
            }
            runCurrent()
            val start = testScheduler.currentTime
            connected()
            testScheduler.advanceTimeBy(SurfaceConfig().capabilityWaitMs)
            runCurrent()

            assertEquals(
                "$timedOut at 2000 ms, probe display released [11], frames closed true",
                "${surfaces.capability.value} at ${failedAt - start} ms, probe display released " +
                    "${helper.released}, frames closed ${device.queues.all { it.closed }}",
            )
        }

    /** A service whose probe window shows 120 ms after it is added; the probe looks every 50 ms. */
    private fun TestScope.windowShownLate(): FakeHost {
        val host = FakeHost()
        val show = host.showWindow
        host.showWindow = { displayId ->
            var overlay: ProbeOverlay? = null
            backgroundScope.launch {
                delay(120)
                overlay = show(displayId)
            }
            ProbeOverlay.Shown { (overlay as? ProbeOverlay.Shown)?.close() }
        }
        return host
    }

    @Test
    fun aProbeRecordsHowManyWindowsAccessibilitySawOnTheProbeDisplayAndAfterHowLong() =
        runTest {
            val host = windowShownLate()
            device.host = host
            val surfaces = surfaces()
            connected()
            testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs)
            runCurrent()

            assertEquals(SurfaceCapability.Available(concurrentTasks = false), surfaces.capability.value)
            assertEquals(
                "probe display 11: 1 window(s) seen by accessibility after 150 ms",
                surfaces.lastWindowCheck,
            )
            assertTrue("the probe window is removed", host.windowsOn(11).isEmpty())
        }

    @Test
    fun aWindowRefusedWhileAccessibilityHasNoTokenForTheNewDisplayYetIsTriedAgainWithinTheWait() =
        runTest {
            // Accessibility adds the service's overlay token for a new display a little after the
            // display exists (WP14 B, run6: refused 3 ms after the helper created it).
            val host = FakeHost()
            val show = host.showWindow
            var tries = 0
            host.showWindow = { displayId ->
                tries++
                if (tries <= 2) ProbeOverlay.Refused("BadTokenException: token null") else show(displayId)
            }
            device.host = host
            val surfaces = surfaces()
            connected()
            testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs)
            runCurrent()

            assertEquals(SurfaceCapability.Available(concurrentTasks = false), surfaces.capability.value)
            assertEquals("tried every 50 ms until it was taken", 3, tries)
            assertEquals(
                "probe display 11: 1 window(s) seen by accessibility after 100 ms",
                surfaces.lastWindowCheck,
            )
            assertTrue("the probe window is removed", host.windowsOn(11).isEmpty())
        }

    @Test
    fun theMainDisplayIsNeverTheProbeDisplayNorAnAgentDisplay() =
        runTest {
            val host = FakeHost()
            val shownOn = ArrayList<Int>()
            val show = host.showWindow
            host.showWindow = { displayId -> show(displayId).also { shownOn += displayId } }
            device.host = host
            helper.createAnswer = Display.DEFAULT_DISPLAY
            val surfaces = surfaces()
            connected()
            val probe = surfaces.capability.value
            val later = FakeHelperCore(pid = 101)
            connected(later)
            later.createAnswer = Display.DEFAULT_DISPLAY
            val allocation = surfaces.agentDisplay(task)

            assertEquals(
                probeFailed("accessibility: the helper gave the main display (0) as the probe display"),
                probe,
            )
            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the helper gave the main display (0) as the agent display",
                ),
                allocation,
            )
            assertEquals("windows shown on", listOf(11), shownOn)
            assertEquals("only the probe display, never the main one", listOf(11), helper.released + later.released)
            assertNull(surfaces.displayOf(task))
        }

    @Test
    fun aProbeDisplayTheHelperDoesNotCreateFailsTheProbe() =
        runTest {
            helper.createAnswer = DisplayResult.FAILED
            val surfaces = surfaces()
            connected()

            assertEquals(
                probeFailed("accessibility: the helper did not create the probe display (-1)"),
                surfaces.capability.value,
            )
            assertTrue(device.queues.single().closed)
        }

    // Capability and the accessibility service

    @Test
    fun aHelperConnectedBeforeTheServiceIsProbedOnlyOnceTheServiceConnects() =
        runTest {
            device.host = null
            val surfaces = surfaces()
            connected()
            val waiting = surfaces.capability.value
            val probesWhileWaiting = helper.calls.count { it == "probe" }
            device.host = FakeHost()
            runCurrent()

            assertEquals(unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_SERVICE), waiting)
            assertEquals(0, probesWhileWaiting)
            assertEquals(SurfaceCapability.Available(concurrentTasks = false), surfaces.capability.value)
            assertEquals(1, helper.calls.count { it == "probe" })
        }

    @Test
    fun eachNewConnectionOfTheServiceIsProbedAgainAndADisconnectedServiceMakesItUnavailable() =
        runTest {
            val surfaces = surfaces()
            connected()
            val first = surfaces.capability.value
            device.host = null
            runCurrent()
            val disconnected = surfaces.capability.value
            // Like a service the system restarted after the app was killed (WP14 B, finding 1): no token.
            device.host = FakeHost().apply { showWindow = { ProbeOverlay.Refused("BadTokenException: token null") } }
            runCurrent()
            testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs + 1)
            runCurrent()
            val restarted = surfaces.capability.value
            device.host = FakeHost()
            runCurrent()

            assertEquals(
                listOf(
                    SurfaceCapability.Available(concurrentTasks = false),
                    unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_SERVICE),
                    probeFailed(
                        "accessibility: the service could not put a window on the probe display within 2000 ms: " +
                            "BadTokenException: token null",
                    ),
                    SurfaceCapability.Available(concurrentTasks = false),
                ),
                listOf(first, disconnected, restarted, surfaces.capability.value),
            )
            assertEquals("probed on each connection", 3, helper.calls.count { it == "probe" })
        }

    @Test
    fun aServiceThatReconnectsWhileATaskUsesAnAgentDisplayIsProbedOnceNoTaskDoes() =
        runTest {
            val surfaces = surfaces()
            connected()
            val mine = surfaces.ready(task)
            device.host = FakeHost()
            runCurrent()
            val whileUsed = surfaces.capability.value
            val probesWhileUsed = helper.calls.count { it == "probe" }
            val stillMine = surfaces.agentDisplay(task)
            surfaces.release(task)
            runCurrent()

            assertEquals(unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, IN_USE), whileUsed)
            assertEquals("not probed while a task uses an agent display", 1, probesWhileUsed)
            assertEquals(SurfaceAllocation.Ready(mine), stillMine)
            assertEquals(SurfaceCapability.Available(concurrentTasks = false), surfaces.capability.value)
            assertEquals(2, helper.calls.count { it == "probe" })
        }

    @Test
    fun noAgentDisplayIsMadeWithAServiceThatWasNotProbed() =
        runTest {
            val surfaces = surfaces()
            connected()
            device.host = FakeHost()
            // The new connection is not followed yet: the capability still says Available.
            val unprobed = surfaces.agentDisplay(task)
            runCurrent()

            assertEquals(
                SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NOT_READY),
                unprobed,
            )
            assertTrue(surfaces.agentDisplay(task) is SurfaceAllocation.Ready)
        }

    // agentDisplay while a probe is under way (B-S2, B-S3)

    /**
     * agentDisplay asked while the probe of a new helper over [host] is under way: the capability
     * then, what it gives and when, given up to the bound ([SurfaceConfig.capabilityWaitMs]).
     */
    private suspend fun TestScope.askedDuringTheProbe(host: ScreenHost): String {
        val source = FakeSource()
        val device = FakeDevice().apply { this.host = host }
        val surfaces = helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(FakeHelperCore(pid = 300))
        runCurrent()
        val start = testScheduler.currentTime
        val during = surfaces.capability.value
        var at = -1L
        val asked = async { surfaces.agentDisplay(task).also { at = testScheduler.currentTime - start } }
        testScheduler.advanceTimeBy(SurfaceConfig().capabilityWaitMs)
        runCurrent()
        if (!asked.isCompleted) {
            asked.cancel()
            return "asked while $during: still waiting after ${testScheduler.currentTime - start} ms"
        }
        return "asked while $during: ${asked.getCompleted()} at $at ms"
    }

    /**
     * agentDisplay asked while the probe of a new helper is in that helper's `probe`, a Binder call
     * that does not return (on a thread of its own, the clock still the test's): what it gives and
     * when, given up to the bound.
     */
    private suspend fun TestScope.askedWhileTheHelperDoesNotAnswer(): String {
        val entered = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val stuck = FakeHelperCore(pid = 300)
        stuck.onCall = { call ->
            if (call == "probe") {
                entered.countDown()
                answer.await(LATCH_S, TimeUnit.SECONDS)
            }
        }
        val threads = Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher()
        try {
            val source = FakeSource()
            val device = FakeDevice().apply { time = testScheduler.timeSource }
            val surfaces = HelperSurfaces(source, device, backgroundScope, SurfaceConfig(), threads)
            source.connect(stuck)
            assertTrue("the probe is in the helper's call", entered.await(LATCH_S, TimeUnit.SECONDS))
            val start = testScheduler.currentTime
            val during = surfaces.capability.value
            val got = surfaces.agentDisplay(task)
            return "asked while $during: $got at ${testScheduler.currentTime - start} ms"
        } finally {
            answer.countDown()
            threads.close()
        }
    }

    @Test
    fun agentDisplayAskedWhileTheProbeIsUnderWayWaitsForItsResultButNoLongerThanTheBound() =
        runTest {
            // Review probe P8: the window shows 120 ms after it is added, seen at the look at 150 ms.
            val got = listOf(askedDuringTheProbe(windowShownLate()), askedWhileTheHelperDoesNotAnswer())

            val ready = SurfaceAllocation.Ready(SurfaceRef(12, SurfaceKind.AGENT))
            val stillProbing =
                SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, STILL_PROBING)
            assertEquals(
                listOf("asked while Unknown: $ready at 150 ms", "asked while Unknown: $stillProbing at 8000 ms"),
                got,
            )
        }

    private companion object {
        const val NO_SERVICE = "the accessibility service is not connected; agent displays are probed again once it is"
        const val IN_USE =
            "the accessibility service connected again; agent displays are probed again once no task uses one"
        const val NOT_READY =
            "the privileged helper or the accessibility service changed or is not connected; they are probed again first"
        const val STILL_PROBING =
            "the privileged helper and the accessibility service were still being probed after 8000 ms"
        const val LATCH_S = 10L
        const val THREADS = 2
    }
}
