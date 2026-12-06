package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The server starting to close ([TaskController.closing], on any thread) and a `task_run` handing
 * its new task the command are one decision: the server starts closing either before the hand-off,
 * and the task is neither followed nor given the command, its run stopped; or after the run took
 * the command, and the task is followed as any other. A task not followed is told stopped, not
 * opening. A pause asked for, or a stop given, right up to that decision withholds the command too:
 * the task is followed, its run stopped as the user's stop, and the command counted is taken back.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, UnconfinedTestDispatcher
@RunWith(AndroidJUnit4::class)
class RunHandOffClosingTest {
    private val task = FakeTask()

    /** Whether [TaskController.closing] was called by the time the run took each command. */
    private val takenAfterClosing = mutableListOf<Boolean>()
    private var closed = false

    /** [task]'s run, which may close the server as it takes a command ([closesOnTake]). */
    private fun runtime(closesOnTake: TaskController?): TaskRuntime =
        object : TaskRuntime by task.run {
            override fun followup(input: UserInput) {
                takenAfterClosing += closed
                task.run.followup(input)
                closesOnTake?.let {
                    it.closing()
                    closed = true
                }
            }
        }

    @Test
    fun aServerThatStartsClosingOnceTheCommandIsCountedAndBeforeTheRunTakesItGivesItNone() =
        runTest(timeout = 10.seconds) {
            val tasks = TaskController(backgroundScope) { _, _ -> StartedTask(task, runtime(null)) }
            tasks.serve(FakeExternal())
            // Closed right as the command is counted for the run, before the run takes it.
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                tasks.view.first { it.handed > 0 }
                tasks.closing()
                closed = true
            }
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()

            assertTrue(closed)
            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals("the run took no command", emptyList<Boolean>(), takenAfterClosing)
            assertEquals(emptyList<String>(), task.run.followups)
            assertEquals(listOf(StopCause.SERVER_CLOSED), task.run.stops)
            assertNull("not followed", tasks.find(task.id))
            assertEquals("the command counted is taken back", 0, tasks.view.value.handed)
        }

    @Test
    fun aTaskOpenedOnceTheServerStartedClosingIsToldStoppedForTheClosing() =
        runTest(timeout = 10.seconds) {
            val gate = CompletableDeferred<Unit>()
            val tasks =
                TaskController(backgroundScope) { _, _ ->
                    gate.await()
                    task.started
                }
            tasks.serve(FakeExternal())
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            tasks.closing()
            gate.complete(Unit)
            runCurrent()

            val started = call.getCompleted() as RunStart.Started
            assertEquals(listOf(StopCause.SERVER_CLOSED), task.run.stops)
            assertEquals("not told as opening", Phase.Stopped(StopCause.SERVER_CLOSED), started.task.phase.value)
        }

    @Test
    fun aTaskStoppedAsItOpenedOnceTheServerStartedClosingIsToldStoppedForThatStop() =
        runTest(timeout = 10.seconds) {
            val gate = CompletableDeferred<Unit>()
            val tasks =
                TaskController(backgroundScope) { _, _ ->
                    gate.await()
                    task.started
                }
            tasks.serve(FakeExternal())
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            tasks.stop()
            tasks.closing()
            gate.complete(Unit)
            runCurrent()
            task.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            val started = call.getCompleted() as RunStart.Started
            assertEquals(listOf(StopCause.USER), task.run.stops)
            assertEquals(Phase.Stopped(StopCause.USER), started.task.phase.value)
        }

    @Test
    fun aServerThatStartsClosingOnceTheRunTookTheCommandLeavesItFollowed() =
        runTest(timeout = 10.seconds) {
            lateinit var tasks: TaskController
            tasks = TaskController(backgroundScope) { _, _ -> StartedTask(task, runtime(tasks)) }
            tasks.serve(FakeExternal())
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()

            assertTrue(closed)
            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals(listOf(false), takenAfterClosing)
            assertEquals(listOf("open settings"), task.run.followups)
            assertEquals("left to the closing", emptyList<StopCause>(), task.run.stops)
            assertNotNull(tasks.find(task.id))
            assertEquals(1, tasks.view.value.handed)
        }

    @Test
    fun aPauseAskedForOnceTheCommandIsCountedAndBeforeTheRunTakesItGivesItNone() =
        runTest(timeout = 10.seconds) {
            val external = FakeExternal()
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            tasks.serve(external)
            // Paused right as the command is counted for the run, before the run takes it.
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                tasks.view.first { it.handed > 0 }
                external.pause()
            }
            val call = async { tasks.run("open settings", TaskOptions()) }
            runCurrent()

            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals("asked for before the run took the command", 1L, external.pauseRequests)
            assertEquals("the run took no command", emptyList<String>(), task.run.followups)
            assertEquals(listOf(StopCause.USER), task.run.stops)
            assertNotNull("followed", tasks.find(task.id))
            assertEquals("the command counted is taken back", 0, tasks.view.value.handed)
        }

    @Test
    fun aStopGivenOnceTheCommandIsCountedAndBeforeTheRunTakesItGivesItNone() =
        runTest(timeout = 10.seconds) {
            val external = FakeExternal()
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            tasks.serve(external)
            external.pauseStopsRun = false
            // Stopped by the user right as the command is counted for the run, before the run takes it.
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                tasks.view.first { it.handed > 0 }
                tasks.stop()
            }
            val call = async { tasks.run("open settings", TaskOptions()) }
            runCurrent()

            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals("the run took no command", emptyList<String>(), task.run.followups)
            assertEquals("stopped once, by the user", listOf(StopCause.USER), task.run.stops)
            assertEquals("the command counted is taken back", 0, tasks.view.value.handed)
        }
}
