@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import android.content.Context
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HeldDisplay
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SpillWatch
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.adapters.surface.ready
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Where a task runs: the plan, the display it holds and gives back, and its screen port. */
@RunWith(AndroidJUnit4::class)
class SurfacePlanTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = TaskId("task-a")
    private val analyzer =
        assemble(
            CapabilitiesOnly,
            ProductConfig(setOf("dev.phoneagent"), setOf("PhoneAgent")),
        ).analyzer

    /** The app's displays over [source] and [device], [helper] connected unless it is `null`. */
    private fun TestScope.surfaces(
        helper: FakeHelperCore? = FakeHelperCore(pid = 100),
        source: FakeSource = FakeSource(),
        device: FakeDevice = FakeDevice(),
    ): HelperSurfaces {
        val surfaces = helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))
        if (helper != null) source.connect(helper)
        runCurrent()
        return surfaces
    }

    private fun TestScope.planner(
        surfaces: HelperSurfaces,
        displayOf: ((TaskId) -> HeldDisplay?)? = null,
    ): DisplayPlanner {
        val io = StandardTestDispatcher(testScheduler)
        return if (displayOf == null) {
            DisplayPlanner(surfaces, io = io)
        } else {
            DisplayPlanner(surfaces, io = io, displayOf = displayOf)
        }
    }

    @Test
    fun aTaskRunsOnTheAgentDisplayItIsGiven() =
        runTest {
            val surfaces = surfaces()

            val plan = planner(surfaces).plan(task)

            assertTrue("$plan", plan is SurfacePlan.Agent)
            plan as SurfacePlan.Agent
            assertEquals(task, plan.task)
            assertSame(surfaces, plan.surfaces)
            assertSame(surfaces.displayOf(task), plan.held)
            assertEquals(setOf(task), surfaces.holders)
        }

    @Test
    fun withoutAnAgentDisplayATaskRunsOnTheMainOneForTheReasonGiven() =
        runTest {
            val noHelper = surfaces(helper = null)
            val tooOld = surfaces(device = FakeDevice().apply { sdk = 33 })
            val full = surfaces().also { it.ready(TaskId("another")) }

            val plans =
                mapOf(
                    "no helper" to planner(noHelper).plan(task),
                    "Android 13" to planner(tooOld).plan(task),
                    "the limit reached" to planner(full).plan(task),
                )

            assertEquals(
                mapOf(
                    "no helper" to SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY),
                    "Android 13" to SurfacePlan.Main(SurfaceUnavailableReason.API_TOO_OLD),
                    "the limit reached" to SurfacePlan.Main(SurfaceUnavailableReason.CREATE_FAILED),
                ),
                plans,
            )
            assertEquals(setOf(TaskId("another")), full.holders)
        }

    @Test
    fun aTaskTheUserWantsInFrontRunsOnTheMainDisplayAsksForNoAgentDisplayAndReadsTheChoiceOnIo() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val surfaces = surfaces(helper)
            val callsBefore = helper.calls.toList()
            var reads = 0
            val planner =
                DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler)) {
                    reads++
                    true
                }

            val planned = async(start = CoroutineStart.UNDISPATCHED) { planner.plan(task) }
            val readsBeforeIo = reads
            val plan = planned.await()

            assertEquals(SurfacePlan.Main(reason = null), plan)
            assertEquals(listOf(0, 1), listOf(readsBeforeIo, reads))
            assertEquals(callsBefore, helper.calls)
            assertEquals(emptySet<TaskId>(), surfaces.holders)
        }

    @Test
    fun aDisplayGoneAsItWasMadeIsGivenBackAndTheTaskRunsOnTheMainDisplay() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val surfaces = surfaces(helper)

            val plan = planner(surfaces) { null }.plan(task)

            assertEquals(SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY), plan)
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals("the probe display, then the task's", listOf(11, 12), helper.released)
        }

    @Test
    fun anAgentPlanGivesItsDisplayBackAlsoWhenItsCallerIsCancelled() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val surfaces = surfaces(helper)
            val plan = planner(surfaces).plan(task) as SurfacePlan.Agent
            helper.muted.clear()
            surfaces.started(task, "com.mail")

            val caller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        plan.release()
                    }
                }
            caller.cancel()
            runCurrent()

            assertTrue(caller.isCompleted)
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            assertEquals(mapOf("com.mail" to false), helper.muted)
        }

    @Test
    fun anAgentPlanTellsWhenItsDisplayIsLostAlsoToACollectorThatComesLater() =
        runTest {
            val source = FakeSource()
            val surfaces =
                helperSurfaces(
                    source,
                    FakeDevice(),
                    SurfaceConfig(maxDisplays = 2),
                    StandardTestDispatcher(testScheduler),
                )
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            val mine = planner(surfaces).plan(task)
            val other = TaskId("task-b")
            val theirs = planner(surfaces).plan(other)
            val early = mutableListOf<String>()
            val collect = UnconfinedTestDispatcher(testScheduler)
            backgroundScope.launch(collect) { mine.lost.collect { early += "mine" } }
            backgroundScope.launch(collect) { theirs.lost.collect { early += "theirs" } }
            surfaces.release(task)
            val beforeTheHelperWent = early.toList()

            source.connect(null)
            runCurrent()
            val late = mutableListOf<Unit>()
            backgroundScope.launch(collect) { theirs.lost.collect { late += it } }

            assertEquals(emptyList<String>(), beforeTheHelperWent)
            assertEquals("only the display held when the helper went", listOf("theirs"), early)
            assertEquals("at once to a collector that comes after", listOf(Unit), late)
            assertEquals(emptyList<Unit>(), SurfacePlan.Main(SurfaceUnavailableReason.PROBE_FAILED).lost.toList())
        }

    @Test
    fun aTaskOnTheMainDisplayReadsTheMainDisplay() =
        runTest {
            val port = screenPort(context, SurfacePlan.Main(SurfaceUnavailableReason.PROBE_FAILED), task, analyzer)

            assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), port.surface)
            assertFalse(port is SpillWatch)
        }

    @Test
    fun aTaskOnAnAgentDisplayReadsItBehindTheSpillWatch() =
        runTest {
            val surfaces = surfaces()
            val plan = planner(surfaces).plan(task) as SurfacePlan.Agent

            val port = screenPort(context, plan, task, analyzer)

            assertTrue(port is SpillWatch)
            assertEquals(SurfaceRef(12, SurfaceKind.AGENT), port.surface)
        }
}
