@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.ProbeReport
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** [HelperSurfaces.reprobe], the setup's "probe again" (WP15 B): what it probes, and when. */
@RunWith(AndroidJUnit4::class)
class SurfaceReprobeTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val available = SurfaceCapability.Available(concurrentTasks = false)

    private fun TestScope.surfaces(): HelperSurfaces =
        helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))

    private fun probes(): Int = helper.calls.count { it == "probe" }

    @Test
    fun theHelperAndTheServiceProbedAlreadyAreProbedAgainAndTheNewResultIsPublished() =
        runTest {
            val surfaces = surfaces()
            source.connect(helper)
            runCurrent()
            val first = surfaces.capability.value
            helper.probeReport = ProbeReport(false, emptyList())
            surfaces.reprobe()
            runCurrent()

            assertEquals(available, first)
            assertEquals(probeFailed("the helper's probe did not pass"), surfaces.capability.value)
            assertEquals(2, probes())
        }

    @Test
    fun whileATaskUsesAnAgentDisplayTheProbeWaitsUntilNoTaskDoes() =
        runTest {
            val surfaces = surfaces()
            source.connect(helper)
            runCurrent()
            val mine = surfaces.ready(task)
            surfaces.reprobe()
            runCurrent()
            val whileUsed = Triple(probes(), surfaces.capability.value, surfaces.agentDisplay(task))
            surfaces.release(task)
            runCurrent()

            assertEquals(Triple(1, available, SurfaceAllocation.Ready(mine)), whileUsed)
            assertEquals(2, probes())
            assertEquals(available, surfaces.capability.value)
        }

    @Test
    fun aProbeAskedForWhileADisplayIsHeldIsNotMadeAgainOnTheNextHelperWhenTheLostTaskReleases() =
        runTest {
            val surfaces = surfaces()
            source.connect(helper)
            runCurrent()
            surfaces.ready(task)
            surfaces.reprobe()
            runCurrent()
            // A new helper in place of the old one: the held display is gone with it, and the
            // probe asked for above is the new helper's first one.
            val next = FakeHelperCore(pid = 101)
            source.connect(next)
            runCurrent()
            val onConnect = next.calls.count { it == "probe" } to surfaces.capability.value
            surfaces.release(task)
            runCurrent()

            assertEquals(1, probes())
            assertEquals(1 to available, onConnect)
            assertEquals(1, next.calls.count { it == "probe" })
            assertEquals(available, surfaces.capability.value)
        }

    @Test
    fun withoutAHelperNothingIsProbedAndTheNextHelperIsProbedOnce() =
        runTest {
            val surfaces = surfaces()
            surfaces.reprobe()
            runCurrent()
            val none = surfaces.capability.value
            source.connect(helper)
            runCurrent()

            assertEquals(
                unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, "the privileged helper is not connected"),
                none,
            )
            assertEquals(available, surfaces.capability.value)
            assertEquals(1, probes())
        }
}
