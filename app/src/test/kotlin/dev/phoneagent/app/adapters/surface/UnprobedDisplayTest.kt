@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.ProbeReport
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A display made without the capability probe, for the debug diagnosis of what the probe checks:
 * it takes a place of the same limit as the tasks' displays, both ways, until it is released.
 */
@RunWith(AndroidJUnit4::class)
class UnprobedDisplayTest {
    private val source = FakeSource()
    private val helper = FakeHelperCore(pid = 100)
    private val diagnosis = TaskId("diagnosis")
    private val users = TaskId("a-users-task")
    private val shape = DisplayShape(720, 1280, 320)
    private val limitReached =
        SurfaceAllocation.Unavailable(
            SurfaceUnavailableReason.CREATE_FAILED,
            "the limit of 1 agent display(s) at once is reached",
        )

    /** The app's displays with the product's limit of one, [helper] connected and probed. */
    private fun TestScope.surfaces(): HelperSurfaces {
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(helper)
        runCurrent()
        return surfaces
    }

    private fun creates(): List<String> = helper.calls.filter { it.startsWith("createDisplay") }

    @Test
    fun anUnprobedDisplayIsHeldAndKeepsATaskFromTheLimitUntilItIsReleased() =
        runTest {
            val surfaces = surfaces()

            val made = surfaces.unprobedDisplay(diagnosis, shape)
            val holders = surfaces.holders
            val held = surfaces.displayOf(diagnosis)?.displayId
            val refused = surfaces.agentDisplay(users)
            val createsWhileHeld = creates()
            surfaces.release(diagnosis)
            val afterRelease = surfaces.agentDisplay(users)

            assertEquals(SurfaceAllocation.Ready(SurfaceRef(12, SurfaceKind.AGENT)), made)
            assertEquals(setOf(diagnosis), holders)
            assertEquals(12, held)
            assertEquals(limitReached, refused)
            assertEquals(
                "the probe's display, then the diagnosis's in its own shape; none for the task",
                listOf("createDisplay 360x720@160", "createDisplay 720x1280@320"),
                createsWhileHeld,
            )
            assertEquals(listOf(11, 12), helper.released)
            assertEquals(SurfaceAllocation.Ready(SurfaceRef(13, SurfaceKind.AGENT)), afterRelease)
        }

    @Test
    fun noUnprobedDisplayIsMadeWhileATaskHoldsThePlaceOfTheLimit() =
        runTest {
            val surfaces = surfaces()
            surfaces.ready(users)

            val refused = surfaces.unprobedDisplay(diagnosis, shape)

            assertEquals(limitReached, refused)
            assertEquals(setOf(users), surfaces.holders)
            assertEquals(listOf("createDisplay 360x720@160", "createDisplay 1080x2340@420"), creates())
        }

    @Test
    fun anUnprobedDisplayAskedForAgainIsTheSameOne() =
        runTest {
            val surfaces = surfaces()

            val first = surfaces.unprobedDisplay(diagnosis, shape)
            val again = surfaces.unprobedDisplay(diagnosis, shape)

            assertEquals(first, again)
            assertEquals(listOf("createDisplay 360x720@160", "createDisplay 720x1280@320"), creates())
        }

    @Test
    fun anUnprobedDisplayNeedsAHelperButNoProbeThatPassed() =
        runTest {
            helper.probeReport = ProbeReport(false, emptyList())
            val surfaces = surfaces()
            val probed = surfaces.capability.value
            val withHelper = surfaces.unprobedDisplay(diagnosis, shape)
            surfaces.release(diagnosis)
            source.connect(null)
            runCurrent()

            val withoutHelper = surfaces.unprobedDisplay(diagnosis, shape)

            assertTrue("$probed", probed is SurfaceCapability.Unavailable)
            assertTrue("$withHelper", withHelper is SurfaceAllocation.Ready)
            assertEquals(
                SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                (withoutHelper as? SurfaceAllocation.Unavailable)?.reason,
            )
        }
}
