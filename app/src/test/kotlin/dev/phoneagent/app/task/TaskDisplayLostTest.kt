package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A task whose agent display is lost: its run stops with an error, the user is told, and the next
 * command starts a new task rather than going on without the display.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class TaskDisplayLostTest {
    private val made = mutableListOf<FakeTask>()

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, _ ->
            FakeTask().also(made::add).started
        }

    @Test
    fun aRunningTaskWhoseDisplayIsLostStopsWithAnErrorAndTheNextCommandStartsANewTask() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            val old = made.single()

            old.displayGone.value = true
            runCurrent()
            val stops = old.run.stops.toList()
            val problem = tasks.view.value.problem
            old.run.phase.value = Phase.Stopped(StopCause.ERROR)
            runCurrent()
            tasks.send("b")
            runCurrent()

            assertEquals(listOf(StopCause.ERROR), stops)
            assertEquals(TaskProblem.DISPLAY_LOST, problem)
            assertEquals("a new task", 2, made.size)
            assertEquals("the old one closed", listOf<Phase>(Phase.Stopped(StopCause.ERROR)), old.closes)
            assertEquals(listOf("a"), old.run.followups)
            assertEquals(listOf("b"), made[1].run.followups)
            assertEquals(null, tasks.view.value.problem)
        }

    @Test
    fun theTaskStartedAfterALostDisplayTakesTheCommandsThatFollow() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            val old = made.single()
            old.displayGone.value = true
            runCurrent()
            old.run.phase.value = Phase.Stopped(StopCause.ERROR)
            runCurrent()
            tasks.send("b")
            runCurrent()
            tasks.send("c")
            runCurrent()

            assertEquals("no third task", 2, made.size)
            assertEquals(listOf("b", "c"), made[1].run.followups)
            assertEquals("the new task is not stopped", emptyList<StopCause>(), made[1].run.stops)
        }

    @Test
    fun aStoppedTaskWhoseDisplayIsLostIsOnlyMarkedAndTheNextCommandStartsANewTask() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            val old = made.single()
            tasks.stop()
            old.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            old.displayGone.value = true
            runCurrent()
            val problem = tasks.view.value.problem
            tasks.send("b")
            runCurrent()

            assertEquals("not stopped again", listOf(StopCause.USER), old.run.stops)
            assertEquals(TaskProblem.DISPLAY_LOST, problem)
            assertEquals("not resumed", 1, old.runs.size)
            assertEquals(2, made.size)
            assertEquals(listOf("b"), made[1].run.followups)
        }

    @Test
    fun aDisplayLostWhileTheNextRunOpensStopsThatRunWithAnErrorAndNothingIsHandedToIt() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            val old = made.single()
            tasks.stop()
            old.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            old.resumeGate = gate
            tasks.send("b")
            runCurrent()

            old.displayGone.value = true
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            val resumed = old.run
            resumed.phase.value = Phase.Stopped(StopCause.ERROR)
            runCurrent()
            tasks.send("c")
            runCurrent()

            assertEquals(listOf(StopCause.ERROR), resumed.stops)
            assertEquals(emptyList<String>(), resumed.followups)
            assertEquals(2, made.size)
            assertEquals(listOf("c"), made[1].run.followups)
        }

    @Test
    fun aForgottenTaskWhoseDisplayIsLostLeavesTheNewOneAlone() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            val old = made.single()
            old.append(TurnStarted(1))
            old.append(command("a"))
            old.append(TurnEnded(1, TurnEndReason.COMPLETED))
            old.run.phase.value = Phase.Done
            runCurrent()
            tasks.newTask()
            runCurrent()
            old.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            tasks.send("b")
            runCurrent()

            old.displayGone.value = true
            runCurrent()

            assertEquals(emptyList<StopCause>(), made[1].run.stops)
            assertEquals(null, tasks.view.value.problem)
        }
}
