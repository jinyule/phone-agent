package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The phone's idle task gives the slot to the computer at once and is closed later, its agent
 * display held until then. The phone's next task, which may need that one display, waits for it;
 * a stop ends the wait, for the commands after it too, and a task the computer starts does not wait.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class GivingWayTest {
    private val questions = StartQuestions()
    private val external = FakeExternal()
    private val started = mutableListOf<FakeTask>()
    private val tool = FakeTask(id = TaskId("test-tool"))
    private val otherTool = FakeTask(id = TaskId("test-other-tool"))
    private val closing = CompletableDeferred<Unit>()

    /** A controller whose planned tasks run where the product's planner puts them, on one agent display. */
    private fun TestScope.controller(): TaskController {
        val io = StandardTestDispatcher(testScheduler)
        val source = FakeSource()
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
        source.connect(FakeHelperCore())
        runCurrent()
        val planner = DisplayPlanner(surfaces, io)
        return TaskController(backgroundScope, questions) { _, options ->
            val id = TaskId("t${started.size + 1}")
            val plan = if (options.planned) planner.plan(id) else SurfacePlan.Main(reason = null)
            FakeTask(plan = plan, id = id).also(started::add).started
        }.also { it.serve(external) }
    }

    /** Starts the phone's task on the agent display; then the computer takes the slot, that task's close held. */
    private suspend fun TestScope.taken(tasks: TaskController) {
        tasks.send("a")
        runCurrent()
        val first = started.single()
        assertTrue("on the agent display: ${first.plan}", first.plan is SurfacePlan.Agent)
        // Its turn is over: an idle task, which gives way.
        first.append(TurnStarted(1))
        first.append(command("a"))
        first.append(TurnEnded(1, TurnEndReason.COMPLETED))
        first.run.phase.value = Phase.Done
        runCurrent()
        first.closeGate = closing
        assertTrue("gives way", tasks.claimForClient(tool.id, tool))
        first.run.phase.value = Phase.Stopped(StopCause.USER)
        runCurrent()
        assertEquals("closing", 1, first.closes.size)
    }

    @Test
    fun theNextTaskWaitsForTheDisplayTheOneBeforeStillHoldsAndGetsIt() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)

            tasks.send("b")
            runCurrent()
            assertEquals("waits", 1, started.size)
            assertTrue(tasks.view.value.starting)
            closing.complete(Unit)
            runCurrent()

            assertTrue("on the agent display: ${started.last().plan}", started.last().plan is SurfacePlan.Agent)
            assertEquals(listOf("b"), started.last().run.followups)
        }

    @Test
    fun aTaskStillClosingIsWaitedForAlsoAfterAnotherOneGaveWaySince() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)
            assertTrue(tasks.claimForClient(otherTool.id, otherTool))
            runCurrent()
            assertEquals("the second one is closed", 1, tool.closes.size)

            tasks.send("b")
            runCurrent()
            assertEquals("waits", 1, started.size)
            closing.complete(Unit)
            runCurrent()

            assertTrue("on the agent display: ${started.last().plan}", started.last().plan is SurfacePlan.Agent)
        }

    @Test
    fun aStopEndsTheWaitAndGivesTheCommandBack() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)
            tasks.send("b")
            runCurrent()

            tasks.stop()
            runCurrent()

            assertEquals("nothing started", 1, started.size)
            assertEquals(TaskView(unsent = Unsent(listOf("b"), given = 1)), tasks.view.value)
        }

    @Test
    fun everyTaskStillClosingIsWaitedFor() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)
            val second = CompletableDeferred<Unit>()
            tool.closeGate = second
            assertTrue(tasks.claimForClient(otherTool.id, otherTool))
            runCurrent()
            assertEquals("the second one is closing", 1, tool.closes.size)

            tasks.send("b")
            closing.complete(Unit)
            runCurrent()
            assertEquals("waits for the second one", 1, started.size)
            second.complete(Unit)
            runCurrent()

            assertEquals(2, started.size)
        }

    @Test
    fun afterAStopEndedTheWaitTheNextCommandStartsWithoutThatDisplay() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)
            tasks.send("b")
            runCurrent()
            tasks.stop()
            runCurrent()

            tasks.send("c")
            runCurrent()

            assertEquals("starts while the display is still held", 2, started.size)
            assertEquals(SurfacePlan.Main(SurfaceUnavailableReason.CREATE_FAILED), started.last().plan)
            assertEquals(listOf("c"), started.last().run.followups)
        }

    @Test
    fun aTaskThatGivesWayAfterThatStopIsWaitedFor() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)
            tasks.send("b")
            runCurrent()
            tasks.stop()
            runCurrent()
            val second = CompletableDeferred<Unit>()
            otherTool.closeGate = second
            external.allow()
            assertTrue(tasks.claimForClient(otherTool.id, otherTool))
            val last = FakeTask(id = TaskId("test-last-tool"))
            assertTrue(tasks.claimForClient(last.id, last))
            runCurrent()
            assertEquals("the second one is closing", 1, otherTool.closes.size)

            tasks.send("c")
            runCurrent()
            val whileClosing = started.size
            second.complete(Unit)
            runCurrent()

            assertEquals("waits", 1, whileClosing)
            assertEquals("the first one still holds its display", 2, started.size)
        }

    @Test
    fun aTaskTheComputerStartsDoesNotWait() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)

            val call = async { tasks.run("open settings", TaskOptions()) }
            runCurrent()

            assertTrue("answered while the display is still held", call.isCompleted)
            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals(SurfacePlan.Main(reason = null), started.last().plan)
        }

    @Test
    fun aTaskTheComputerStartedMeanwhileLeavesTheWaitToThePhonesNextTask() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            taken(tasks)
            val call = async { tasks.run("open settings", TaskOptions()) }
            runCurrent()
            assertTrue("started", call.isCompleted)
            val computers = started.last()

            tasks.send("b")
            runCurrent()
            computers.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            val whileClosing = started.size
            closing.complete(Unit)
            runCurrent()

            assertEquals("waits for the display still held", 2, whileClosing)
            assertTrue("on the agent display: ${started.last().plan}", started.last().plan is SurfacePlan.Agent)
            assertEquals(listOf("b"), started.last().run.followups)
        }
}
