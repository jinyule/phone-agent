package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The user stopping a task the computer started: its run stops, and the computer is paused, so it
 * starts no task in its place until the user allows it again. The computer's own `task_cancel` and
 * a stop that is not the user's pause nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class RunTaskUserStopTest {
    private val computer = FakeTask(id = TaskId("test-run"))
    private val external = FakeExternal()
    private var startGate: CompletableDeferred<Unit>? = null

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, _ ->
            startGate?.await()
            computer.started
        }.also {
            it.serve(external)
            runCurrent()
        }

    private fun TestScope.started(tasks: TaskController): TrackedTask {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        return (call.getCompleted() as RunStart.Started).task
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
