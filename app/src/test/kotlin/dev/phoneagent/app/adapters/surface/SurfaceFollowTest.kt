@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.HelperSource
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * How [HelperSurfaces] follows the helper and the accessibility service (WP14 r1 B-S2): each probe
 * in its own job, which a change to another helper or connection cancels without waiting for it;
 * a failure while following is PROBE_FAILED naming only the exception's class, and the next change
 * is followed as usual.
 */
@RunWith(AndroidJUnit4::class)
class SurfaceFollowTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val available = SurfaceCapability.Available(concurrentTasks = false)

    private fun TestScope.surfaces(from: HelperSource = source): HelperSurfaces =
        helperSurfaces(from, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))

    /** Connects [next] and follows the change. */
    private fun TestScope.connected(next: HelperCore?) {
        source.connect(next)
        runCurrent()
    }

    @Test
    fun aProbeThatNeverEndsYieldsToTheNextHelperWhichIsProbed() =
        runTest {
            // The first probe window is never answered: that probe waits until it is cancelled.
            device.host = StuckWindows(hangs = 1)
            val surfaces = surfaces()
            connected(helper)
            testScheduler.advanceTimeBy(HOUR_MS)
            runCurrent()
            val stuck = surfaces.capability.value
            val next = FakeHelperCore(pid = 101)
            connected(next)

            assertEquals(listOf(SurfaceCapability.Unknown, available), listOf(stuck, surfaces.capability.value))
            assertEquals("the first probe's display released as it yielded", listOf(11), helper.released)
            assertTrue("every probe display's frames closed", device.queues.all { it.closed })
            assertEquals(1, next.calls.count { it == "probe" })
            assertTrue(surfaces.agentDisplay(task) is SurfaceAllocation.Ready)
        }

    @Test
    fun aHelperCallThatNeverReturnsDoesNotHoldUpTheNextHelper() =
        runBlocking {
            // A Binder call that does not return cannot be cut off: the probe in it is left behind.
            val entered = CountDownLatch(1)
            val answer = CountDownLatch(1)
            helper.onCall = { call ->
                if (call == "probe") {
                    entered.countDown()
                    answer.await(LATCH_S, TimeUnit.SECONDS)
                }
            }
            val threads = Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher()
            val scope = CoroutineScope(SupervisorJob() + threads)
            try {
                val surfaces = HelperSurfaces(source, device, scope, SurfaceConfig(), threads)
                source.connect(helper)
                assertTrue("the first probe is in the helper's call", entered.await(LATCH_S, TimeUnit.SECONDS))
                val next = FakeHelperCore(pid = 101)
                source.connect(next)
                val probed = withTimeoutOrNull(WAIT_MS) { surfaces.capability.first { it == available } }

                assertEquals(available, probed)
                assertEquals(1, next.calls.count { it == "probe" })
            } finally {
                answer.countDown()
                scope.cancel()
                threads.close()
            }
        }

    @Test
    fun aChangeOfNeitherTheHelperNorTheServiceLeavesTheProbeUnderWayAlone() =
        runTest {
            // The probe window is refused (no token yet) for its first 300 ms.
            val host = FakeHost()
            val show = host.showWindow
            val start = testScheduler.currentTime
            host.showWindow = { displayId ->
                if (testScheduler.currentTime - start < 300) ProbeOverlay.Refused("token null") else show(displayId)
            }
            device.host = host
            val surfaces = surfaces()
            connected(helper)
            testScheduler.advanceTimeBy(100)
            // The same helper again (the source told its listeners once more).
            connected(helper)
            testScheduler.advanceTimeBy(SurfaceConfig().probeWindowWaitMs)
            runCurrent()

            assertEquals(available, surfaces.capability.value)
            assertEquals(listOf("probe", "createDisplay 360x720@160", "releaseDisplay 11"), helper.calls)
        }

    /** A source whose [current] throws [fault] once, when set. */
    private class Faulty(
        private val inner: FakeSource,
    ) : HelperSource by inner {
        var fault: RuntimeException? = null

        override fun current(): HelperCore? {
            fault?.let {
                fault = null
                throw it
            }
            return inner.current()
        }
    }

    @Test
    fun aFailureWhileFollowingIsProbeFailedNamingOnlyItsClassAndTheNextChangeIsFollowed() =
        runTest {
            val faulty = Faulty(source)
            val surfaces = surfaces(faulty)
            val host = FakeHost()
            val show = host.showWindow
            var throwing = true
            host.showWindow = { displayId ->
                if (throwing) error("BadTokenException: raw system text") else show(displayId)
            }
            device.host = host
            val got = ArrayList<SurfaceCapability>()

            connected(helper)
            got += surfaces.capability.value
            throwing = false
            connected(FakeHelperCore(pid = 101))
            got += surfaces.capability.value
            faulty.fault = SecurityException("raw helper text")
            connected(FakeHelperCore(pid = 102))
            got += surfaces.capability.value
            connected(FakeHelperCore(pid = 103))
            got += surfaces.capability.value

            assertEquals(
                listOf(
                    probeFailed("the probe threw java.lang.IllegalStateException"),
                    available,
                    probeFailed("following the helper and the service threw java.lang.SecurityException"),
                    available,
                ),
                got,
            )
        }

    /**
     * Every capability published while [change] happens during the probe (as its window is shown),
     * and how many probes ran, of the first helper and then of whichever is current.
     */
    private suspend fun TestScope.changedDuringTheProbe(change: (FakeSource, FakeDevice) -> Unit): String {
        val source = FakeSource()
        val device = FakeDevice()
        val first = FakeHost()
        val show = first.showWindow
        first.showWindow = { displayId ->
            change(source, device)
            show(displayId)
        }
        device.host = first
        val surfaces = helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))
        val published = ArrayList<SurfaceCapability>()
        val every = UnconfinedTestDispatcher(testScheduler)
        backgroundScope.launch(every) { surfaces.capability.collect { published += it } }
        val probing = FakeHelperCore(pid = 100)
        source.connect(probing)
        runCurrent()
        testScheduler.advanceTimeBy(SurfaceConfig().capabilityWaitMs)
        runCurrent()
        val probes = (listOf(probing) + listOfNotNull(source.helper as? FakeHelperCore)).distinct()
        return "$published, probes ${probes.map { helper -> helper.calls.count { it == "probe" } }}"
    }

    @Test
    fun aProbeWhoseHelperOrServiceChangedMeanwhileIsNotPublished() =
        runTest {
            // Review probe P5, and the helper's own change: nothing of the old pair is ever published.
            val next = FakeHelperCore(pid = 101)
            val got =
                listOf(
                    changedDuringTheProbe { _, device -> device.host = FakeHost() },
                    changedDuringTheProbe { _, device -> device.host = null },
                    changedDuringTheProbe { source, _ -> source.connect(next) },
                )

            val noHelper = unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_HELPER)
            val noService = unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_SERVICE)
            val unknown = SurfaceCapability.Unknown
            assertEquals(
                listOf(
                    "${listOf(noHelper, unknown, available)}, probes [2]",
                    "${listOf(noHelper, unknown, noService)}, probes [1]",
                    "${listOf(noHelper, unknown, available)}, probes [1, 1]",
                ),
                got,
            )
        }

    @Test
    fun aHelperThatChangesWhileTheDisplayIsMadeGivesNoDisplayAndNoLostTask() =
        runTest {
            // Review probe P4: the helper changes while agentDisplay waits for the display to appear.
            val surfaces = surfaces()
            val lost = ArrayList<TaskId>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { surfaces.lost.collect { lost += it } }
            connected(helper)
            val next = FakeHelperCore(pid = 101).apply { nextDisplay = 40 }
            var switched = false
            device.exists = { displayId ->
                if (displayId == 12 && !switched) {
                    switched = true
                    source.connect(next)
                }
                switched
            }

            val allocation = surfaces.agentDisplay(task)
            val madeFrames = device.queues.last()
            runCurrent()
            val again = surfaces.agentDisplay(task)

            val notReady = SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NOT_READY)
            assertEquals(notReady, allocation)
            assertTrue("the frames of the display made closed", madeFrames.closed)
            assertEquals("the old helper is not asked to release", listOf(11), helper.released)
            assertEquals(emptyList<TaskId>(), lost)
            assertEquals(SurfaceAllocation.Ready(SurfaceRef(41, SurfaceKind.AGENT)), again)
        }

    private companion object {
        const val NO_HELPER = "the privileged helper is not connected"
        const val NO_SERVICE = "the accessibility service is not connected; agent displays are probed again once it is"
        const val NOT_READY =
            "the privileged helper or the accessibility service changed or is not connected; they are probed again first"
        const val HOUR_MS = 3_600_000L
        const val LATCH_S = 10L
        const val THREADS = 4
        const val WAIT_MS = 10_000L
    }
}
