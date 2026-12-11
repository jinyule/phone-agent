@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import android.content.Context
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidScreen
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
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import kotlin.time.Duration.Companion.seconds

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

    /** A tuning of the policy other than the default, which the port judges swipes by. */
    private val tuning = PolicyTuning(unknownReachCells = 1, gestureFrameMs = 70)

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

    /**
     * Two displays lost with their helper at once: each plan hears of its own loss, whichever is
     * sent first (the app's limit is one display today; the plans must not rely on it).
     */
    @Test
    fun eachPlanHearsOfItsOwnLossAlsoWhenAnotherTasksLossComesFirst() =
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
            val theirs = planner(surfaces).plan(TaskId("task-b"))
            val heard = mutableListOf<String>()
            val collect = UnconfinedTestDispatcher(testScheduler)
            backgroundScope.launch(collect) { mine.lost.collect { heard += "mine" } }
            backgroundScope.launch(collect) { theirs.lost.collect { heard += "theirs" } }

            source.connect(null)
            runCurrent()

            assertEquals(listOf("mine", "theirs"), heard.sorted())
        }

    @Test
    fun aPlannerCancelledOnceTheDisplayIsMadeGivesItBackAndTheNextTaskGetsOne() =
        runTest(timeout = 10.seconds) {
            val helper = FakeHelperCore(pid = 100)
            val surfaces = surfaces(helper)
            lateinit var caller: Job
            var made = false
            var delivered = false
            val planner =
                planner(surfaces) { id ->
                    val held = checkNotNull(surfaces.displayOf(id))
                    made = true
                    caller.cancel()
                    held
                }
            // On another dispatcher than the planner's: the plan would come back by a dispatch.
            caller =
                launch {
                    planner.plan(task)
                    delivered = true
                }

            runCurrent()
            caller.join()
            val holdersAfter = surfaces.holders
            val releasedAfter = helper.released.toList()
            val next = planner(surfaces).plan(TaskId("task-b"))

            assertTrue("the display had been made", made)
            assertTrue(caller.isCancelled)
            assertFalse("the plan never reached its caller", delivered)
            assertEquals("a planner cancelled leaves no holder", emptySet<TaskId>(), holdersAfter)
            assertEquals("the probe display, then the task's", listOf(11, 12), releasedAfter)
            assertTrue("the next task gets a display: $next", next is SurfacePlan.Agent)
        }

    @Test
    fun aPlannerThatFailsOnceTheDisplayIsMadeGivesItBackAndThrowsTheFailure() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val surfaces = surfaces(helper)
            val broken = LookupFailed()

            val thrown = thrownBy { planner(surfaces) { throw broken }.plan(task) }

            assertSame(broken, thrown)
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals("the probe display, then the task's", listOf(11, 12), helper.released)
        }

    @Test
    fun aPlannerCancelledOnItsOwnDispatcherAlsoGivesTheDisplayBack() =
        runTest(timeout = 10.seconds) {
            val helper = FakeHelperCore(pid = 100)
            val surfaces = surfaces(helper)
            val io = StandardTestDispatcher(testScheduler)
            lateinit var caller: Job
            var delivered: SurfacePlan? = null
            val planner =
                DisplayPlanner(surfaces, io = io, displayOf = { id ->
                    caller.cancel()
                    surfaces.displayOf(id)
                })
            // No dispatch back to the caller: the plan is dropped as the planner's work is cancelled with it.
            caller = launch(io) { delivered = planner.plan(task) }

            runCurrent()
            caller.join()

            assertTrue(caller.isCancelled)
            assertEquals("the plan never reached its caller", null, delivered)
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals("the probe display, then the task's", listOf(11, 12), helper.released)
        }

    /** The [LookupFailed] [block] throws, `null` when it returns. */
    private suspend fun thrownBy(block: suspend () -> Unit): LookupFailed? =
        try {
            block()
            null
        } catch (expected: LookupFailed) {
            expected
        }

    /** A failure of the test's own, so that nothing else is caught for it. */
    private class LookupFailed : RuntimeException("the display could not be looked up")

    @Test
    fun aCollectorThatComesAsTheDisplayGoesHearsOfItOnce() =
        runTest {
            val source = FakeSource()
            val device = FakeDevice()
            val surfaces = helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            val plan = planner(surfaces).plan(task)
            val heard = mutableListOf<Unit>()
            val collect = UnconfinedTestDispatcher(testScheduler)
            // The display's frames close once it is marked gone and before the loss is sent: the
            // collector comes in between, so it sees the display gone and hears the loss as well.
            device.queues.last().onClose = { backgroundScope.launch(collect) { plan.lost.collect { heard += it } } }

            source.connect(null)
            runCurrent()

            assertEquals(listOf(Unit), heard)
        }

    @Test
    fun aTaskOnTheMainDisplayReadsTheMainDisplay() =
        runTest {
            val port =
                screenPort(context, SurfacePlan.Main(SurfaceUnavailableReason.PROBE_FAILED), task, analyzer, tuning)

            assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), port.surface)
            assertFalse(port is SpillWatch)
            assertSame(tuning, (port as AndroidScreen).tuning)
        }

    @Test
    fun aTaskOnAnAgentDisplayReadsItBehindTheSpillWatch() =
        runTest {
            val surfaces = surfaces()
            val plan = planner(surfaces).plan(task) as SurfacePlan.Agent

            val port = screenPort(context, plan, task, analyzer, tuning)

            assertTrue(port is SpillWatch)
            assertEquals(SurfaceRef(12, SurfaceKind.AGENT), port.surface)
            assertSame(tuning, ((port as SpillWatch).port as AndroidScreen).tuning)
        }

    @Test
    fun closingTheAgentDisplaysPortClosesThePortBehindTheSpillWatch() =
        runTest {
            val plan = planner(surfaces()).plan(task) as SurfacePlan.Agent
            val port = screenPort(context, plan, task, analyzer, tuning) as SpillWatch
            val inner = port.port as AndroidScreen
            assertFalse(inner.closed)

            port.close()

            assertTrue(inner.closed)
        }
}
