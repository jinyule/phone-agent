@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.privileged.DisplayResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How a task gets an agent display from the app's SurfaceManager over the helper (WP14 design §1,
 * C2, C7): one per task up to the limit, and a reason when there is none. Release, mutes and
 * handoffs are in [HelperSurfacesTest].
 */
@RunWith(AndroidJUnit4::class)
class HelperSurfacesDisplaysTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val other = TaskId("t2")

    private fun TestScope.surfaces(
        config: SurfaceConfig = SurfaceConfig(),
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): HelperSurfaces = helperSurfaces(source, device, config, io)

    /** Connects [helper] and runs its probe. */
    private fun TestScope.connected(next: HelperCore = helper) {
        source.connect(next)
        runCurrent()
    }

    @Test
    fun severalDisplaysAtOnceAllowConcurrentTasks() =
        runTest {
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()

            assertEquals(SurfaceCapability.Available(concurrentTasks = true), surfaces.capability.value)
        }

    // agentDisplay (C2, C7)

    @Test
    fun aTaskGetsADisplayShapedLikeTheMainOneOnceAndTheSameOneAgain() =
        runTest {
            val surfaces = surfaces()
            connected()
            device.main = DisplayShape(3120, 1440, 560)

            val first = surfaces.agentDisplay(task)
            val again = surfaces.agentDisplay(task)

            assertEquals(SurfaceAllocation.Ready(SurfaceRef(12, SurfaceKind.AGENT)), first)
            assertEquals(first, again)
            assertEquals(1, helper.calls.count { it == "createDisplay 1080x2340@420" })
            assertEquals(SurfaceKind.AGENT, surfaces.displayOf(task)?.ref?.kind)
        }

    @Test
    fun eachTaskHasItsOwnDisplayUpToTheLimit() =
        runTest {
            val two = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()

            val a = two.ready(task)
            val b = two.ready(other)

            assertEquals(listOf(12, 13), listOf(a.displayId, b.displayId))
        }

    @Test
    fun beyondTheLimitASecondTaskGetsNoDisplayRatherThanTheFirstOne() =
        runTest {
            val one = surfaces()
            connected()
            one.ready(task)

            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the limit of 1 agent display(s) at once is reached",
                ),
                one.agentDisplay(other),
            )
        }

    @Test
    fun atTheLimitTheHelperIsNotAskedForAnotherDisplay() =
        runTest {
            val one = surfaces()
            connected()
            one.ready(task)
            val before = helper.calls.toList()

            val refused = one.agentDisplay(other)

            assertEquals(SurfaceUnavailableReason.CREATE_FAILED, (refused as? SurfaceAllocation.Unavailable)?.reason)
            assertEquals("no call to the helper", before, helper.calls)
        }

    @Test
    fun aDisplayThatIsRefusedFailsOrNeverAppearsIsCreateFailedAndCleanedUp() =
        runTest {
            val surfaces = surfaces()
            connected()
            val wrong = ArrayList<String>()
            val cases =
                listOf(
                    DisplayResult.REFUSED to "the helper refused to create the display",
                    DisplayResult.FAILED to "creating the display failed in the helper",
                    null to "display 12 did not appear within 2000 ms",
                )
            for ((answer, why) in cases) {
                helper.createAnswer = answer
                device.exists = { false }
                val made = surfaces.agentDisplay(task)
                val expected = SurfaceAllocation.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, why)
                if (made != expected) wrong += "$why: $made"
                if (!device.queues.last().closed) wrong += "$why: frames left open"
            }

            assertEquals(emptyList<String>(), wrong)
            assertEquals("only the display that was made is released", listOf(11, 12), helper.released)
        }

    @Test
    fun withoutACapabilityTheReasonIsReturnedAndAHelperThatStopsAnsweringIsNotReady() =
        runTest {
            val surfaces = surfaces()
            val none = surfaces.agentDisplay(task)
            connected()
            helper.onCall = { if (it.startsWith("createDisplay")) helper.fail = "the helper is gone" }

            val dying = surfaces.agentDisplay(task)

            assertEquals(
                SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_HELPER),
                none,
            )
            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                    "createDisplay 1080x2340@420: the helper is gone",
                ),
                dying,
            )
        }

    @Test
    fun theHoldersAreTheTasksWithADisplayNotReleasedOrGone() =
        runTest {
            // What the debug self-checks read before they make a display of their own.
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            connected()
            val none = surfaces.holders
            surfaces.ready(task)
            surfaces.ready(other)
            val both = surfaces.holders

            surfaces.release(task)
            val afterRelease = surfaces.holders
            connected(FakeHelperCore(pid = 101))

            assertEquals(emptySet<TaskId>(), none)
            assertEquals(setOf(task, other), both)
            assertEquals(setOf(other), afterRelease)
            assertEquals("a display gone with its helper is held by nobody", emptySet<TaskId>(), surfaces.holders)
        }

    private companion object {
        const val NO_HELPER = "the privileged helper is not connected"
    }
}
