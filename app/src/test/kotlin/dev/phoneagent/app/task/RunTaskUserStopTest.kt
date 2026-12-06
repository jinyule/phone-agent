package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The user stopping a task the computer started: its run stops, and the computer is paused, so it
 * starts no task in its place until the user allows it again, also a `task_run` already waiting for
 * that task to give way. The computer's own `task_cancel` and a stop that is not the user's pause
 * nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class RunTaskUserStopTest {
    private val computer = FakeTask(id = TaskId("test-run"))
    private val next = FakeTask(id = TaskId("test-next-run"))
    private val external = FakeExternal()
    private var startGate: CompletableDeferred<Unit>? = null
    private var opened = 0

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, _ ->
            startGate?.await()
            if (opened++ == 0) computer.started else next.started
        }.also {
            it.serve(external)
            runCurrent()
        }

    private fun TestScope.started(tasks: TaskController): TrackedTask {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        return (call.getCompleted() as RunStart.Started).task
    }

    /** A task the computer started, its turn over; then a next `task_run`, waiting for it to give way. */
    private fun TestScope.waitingForTheTaskShown(tasks: TaskController): Deferred<RunStart> {
        started(tasks)
        computer.append(TurnStarted(1))
        computer.append(command("open settings"))
        computer.append(TurnEnded(1, TurnEndReason.COMPLETED))
        computer.run.phase.value = Phase.Done
        runCurrent()
        assertFalse(tasks.view.value.busy)
        val call = async { tasks.run("open mail", TaskOptions(unattended = true)) }
        runCurrent()
        assertEquals("the task shown is stopped to give way", listOf(StopCause.USER), computer.run.stops)
        assertFalse(call.isCompleted)
        return call
    }

    @Test
    fun theUsersStopStopsItsRunAndPausesTheComputer() =
        runTest {
            val tasks = controller()
            started(tasks)

            tasks.stop()
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertEquals(1, external.pauses)
        }

    @Test
    fun theUsersStopWhileItOpensPausesTheComputerAndStopsItOnceOpen() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()

            tasks.stop()
            runCurrent()
            assertEquals(1, external.pauses)
            startGate?.complete(Unit)
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(emptyList<String>(), computer.run.followups)
            call.getCompleted()
        }

    @Test
    fun theUsersStopWhileATaskRunWaitsForTheTaskShownOpensNoTaskThoughThePauseIsNotThroughYet() =
        runTest {
            external.pauseGate = CompletableDeferred()
            val tasks = controller()
            val call = waitingForTheTaskShown(tasks)

            tasks.stop()
            runCurrent()
            assertEquals(1, external.pauses)
            assertFalse("the server's pause waits for its lock", external.paused)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertEquals(RunStart.Busy, call.getCompleted())
            assertEquals("no task opened in its place", 1, opened)
            assertEquals(emptyList<String>(), next.run.followups)
        }

    @Test
    fun aPauseOfTheComputerWhileATaskRunWaitsForTheTaskShownOpensNoTask() =
        runTest {
            val tasks = controller()
            val call = waitingForTheTaskShown(tasks)

            // Paused from the server's notification, which leaves the task shown to the run waiting.
            external.paused = true
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertEquals(RunStart.Busy, call.getCompleted())
            assertEquals("no task opened in its place", 1, opened)
            assertEquals(emptyList<String>(), next.run.followups)
        }

    @Test
    fun aPauseAskedForWhileATaskRunWaitsForTheTaskShownOpensNoTaskAlsoOnceAllowedAgain() =
        runTest {
            val tasks = controller()
            val call = waitingForTheTaskShown(tasks)

            // Asked for and allowed again before the task shown has stopped.
            backgroundScope.launch { external.pause() }
            runCurrent()
            external.paused = false
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertEquals(RunStart.Busy, call.getCompleted())
            assertEquals("no task opened in its place", 1, opened)
            assertEquals(emptyList<String>(), next.run.followups)
        }

    @Test
    fun aPauseAskedForWhileATaskRunOpensStopsItsRunAsTheUsersStopAndGivesItNoCommand() =
        runTest {
            startGate = CompletableDeferred()
            external.pauseGate = CompletableDeferred()
            val tasks = controller()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()

            // Not through the slot: as when the pause comes from elsewhere than the task shown.
            backgroundScope.launch { external.pause() }
            runCurrent()
            assertFalse("the pause waits", external.paused)
            startGate?.complete(Unit)
            runCurrent()

            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertEquals(emptyList<String>(), computer.run.followups)
            assertEquals(0, tasks.view.value.handed)
        }

    @Test
    fun aTaskRunThatWaitedForTheTaskShownOpensItsTaskWhenNoStopCameMeanwhile() =
        runTest {
            val tasks = controller()
            val call = waitingForTheTaskShown(tasks)

            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals(2, opened)
            assertEquals(listOf("open mail"), next.run.followups)
        }

    @Test
    fun aStopThatIsNotTheUsersPausesNothing() =
        runTest {
            val tasks = controller()
            started(tasks)

            tasks.stop(StopCause.ERROR)
            runCurrent()
            assertEquals(listOf(StopCause.ERROR), computer.run.stops)
            assertEquals(0, external.pauses)
        }

    @Test
    fun theComputersOwnCancelPausesNothing() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            val cancel = async { task.cancel() }
            runCurrent()
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            cancel.await()

            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertEquals(0, external.pauses)
        }

    @Test
    fun theChatsOwnTaskStoppedPausesNothing() =
        runTest {
            val phone = FakeTask()
            val tasks = TaskController(backgroundScope) { _, _ -> phone.started }
            tasks.serve(external)
            runCurrent()
            tasks.send("open mail")
            runCurrent()

            tasks.stop()
            runCurrent()
            assertEquals(listOf(StopCause.USER), phone.run.stops)
            assertEquals(0, external.pauses)
        }
}
