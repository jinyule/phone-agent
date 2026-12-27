package dev.phoneagent.app.task

import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** While the user signs in to ChatGPT, no task starts or goes on, whoever asks and wherever it would run. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class SignInHoldTest {
    private val leases = SurfaceLeases()
    private val phone = FakeTask()
    private val computer = FakeTask(id = PC)
    private val external = FakeExternal()
    private val starts = mutableListOf<TaskOptions>()
    private var startGate: CompletableDeferred<Unit>? = null

    private fun TestScope.controller(task: suspend () -> FakeTask = { phone }): TaskController =
        TaskController(backgroundScope) { _, options ->
            starts += options
            startGate?.await()
            task().started
        }.also {
            it.serve(external)
            runCurrent()
        }

    private fun TaskController.held(): AutoCloseable? = holdPhoneForSignIn(leases)

    /** Whether a call on the main display would be let through now. */
    private fun displayFree(): Boolean =
        leases.take(Display.DEFAULT_DISPLAY).also { if (it) leases.give(Display.DEFAULT_DISPLAY) }

    /** [task] does [text] and is idle again. */
    private fun TestScope.done(
        tasks: TaskController,
        task: FakeTask = phone,
        text: String = "open mail",
    ) {
        tasks.send(text)
        runCurrent()
        task.append(TurnStarted(1))
        task.append(command(text))
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        runCurrent()
        assertFalse(tasks.view.value.busy)
    }

    private fun TestScope.givenBack(
        tasks: TaskController,
        text: String,
    ) {
        tasks.send(text)
        runCurrent()
        val view = tasks.view.value
        assertEquals(listOf(TaskProblem.SIGNING_IN, false), listOf(view.problem, view.busy))
        assertEquals(listOf(text), tasks.takeUnsent())
    }

    @Test
    fun aCommandStartsNoTaskUntilTheSignInIsOver() =
        runTest {
            val tasks = controller()
            val hold = checkNotNull(tasks.held())
            givenBack(tasks, "open mail")
            assertEquals(emptyList<TaskOptions>(), starts)
            assertFalse(displayFree())

            hold.close()
            assertNull("nothing is said any more", tasks.view.value.problem)
            assertTrue(displayFree())
            tasks.send("open mail")
            runCurrent()
            assertEquals(listOf("open mail"), phone.run.followups)
        }

    @Test
    fun anIdleTaskDoesNotGoOnNeitherInItsRunNorInANextOne() =
        runTest {
            for (stopped in listOf(false, true)) {
                val task = FakeTask()
                val tasks = controller { task }
                done(tasks, task)
                if (stopped) task.run.phase.value = Phase.Stopped(StopCause.USER)
                runCurrent()
                val hold = checkNotNull(tasks.held())
                givenBack(tasks, "go on")
                assertEquals("stopped: $stopped", listOf(listOf("open mail")), task.runs.map { it.followups })

                hold.close()
                tasks.send("go on")
                runCurrent()
                assertEquals("stopped: $stopped", "go on", task.run.followups.last())
                assertEquals("stopped: $stopped", if (stopped) 2 else 1, task.runs.size)
            }
        }

    @Test
    fun aTaskOnItsAgentDisplayIsKeptBackToo() =
        runTest {
            val source = FakeSource()
            val io = StandardTestDispatcher(testScheduler)
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            val planner = DisplayPlanner(surfaces, io = io)
            val plans = mutableListOf<SurfacePlan>()
            var task: FakeTask? = null
            val tasks =
                controller {
                    val plan = planner.plan(TASK).also { plans += it }
                    FakeTask(plan = plan).also { task = it }
                }

            val first = checkNotNull(tasks.held())
            givenBack(tasks, "open mail")
            assertEquals("no display is asked for", emptyList<SurfacePlan>(), plans)
            first.close()

            tasks.send("open mail")
            runCurrent()
            assertTrue("${plans.single()}", plans.single() is SurfacePlan.Agent)
            val run = checkNotNull(task).run
            assertNull("not beside a task at work", tasks.held())
            checkNotNull(task).append(TurnStarted(1))
            checkNotNull(task).append(command("open mail"))
            checkNotNull(task).append(TurnEnded(1, TurnEndReason.COMPLETED))
            run.phase.value = Phase.Done
            runCurrent()

            val second = checkNotNull(tasks.held())
            givenBack(tasks, "go on")
            assertEquals(listOf("open mail"), run.followups)
            second.close()
        }

    @Test
    fun theComputerFindsTheSlotTaken() =
        runTest {
            val tasks = controller()
            val hold = checkNotNull(tasks.held())
            val run = async { tasks.run("open mail", TaskOptions()) }
            val claim = async { tasks.claimForClient(PC, computer) }
            runCurrent()
            assertEquals(listOf(RunStart.Busy, false), listOf(run.await(), claim.await()))
            assertEquals(emptyList<TaskOptions>(), starts)

            hold.close()
            assertTrue(tasks.claimForClient(PC, computer))
        }

    @Test
    fun noSignInWhileATaskHasWorkIsOpeningOrStopping() =
        runTest {
            val tasks = controller()
            startGate = CompletableDeferred()
            tasks.send("open mail")
            assertNull("the command waits", tasks.held())
            runCurrent()
            assertNull("the task opens", tasks.held())
            startGate?.complete(Unit)
            runCurrent()
            assertNull("the run has the command", tasks.held())
            phone.append(TurnStarted(1))
            phone.append(command("open mail"))
            phone.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertNull("the run works", tasks.held())

            tasks.stop()
            phone.append(TurnEnded(1, TurnEndReason.STOPPED))
            phone.run.phase.value = Phase.Idle
            runCurrent()
            assertNull("the run has not stopped yet", tasks.held())
            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertNotNull(tasks.held())
        }

    @Test
    fun noSignInWhileTheComputersToolTaskIsOpenOrTheServerBeforeStillRuns() =
        runTest {
            val tasks = controller()
            external.open = PC
            assertNull("open", tasks.held())
            external.open = null
            external.opening = true
            assertNull("opening", tasks.held())
            external.opening = false

            external.latest.value = computer.run
            tasks.serve(null)
            assertNull("the run of the server before", tasks.held())
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            assertNotNull(tasks.held())
        }

    @Test
    fun noSignInWhileTheComputersRunWaitsForTheIdleTaskToStop() =
        runTest {
            val given = ArrayDeque(listOf(phone, computer))
            val tasks = controller { given.removeFirst() }
            done(tasks)
            val run = backgroundScope.async { tasks.run("read the news", TaskOptions(planned = false)) }
            runCurrent()
            assertEquals("waiting, and nothing shown of it", false to false, run.isCompleted to tasks.view.value.busy)
            assertNull("a task is about to start", tasks.held())

            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(listOf("read the news"), computer.run.followups)
        }

    @Test
    fun oneSignInAtATimeAndAHoldClosedTwiceFreesOnlyItsOwn() =
        runTest {
            val tasks = controller()
            val first = checkNotNull(tasks.held())
            assertNull(tasks.held())
            first.close()
            val second = checkNotNull(tasks.held())
            first.close()
            assertFalse(displayFree())
            givenBack(tasks, "open mail")
            second.close()
            assertTrue(displayFree())
        }

    @Test
    fun aCallStillOnTheMainDisplayKeepsTheSignInFromStartingAndHoldsNothing() =
        runTest {
            val tasks = controller()
            assertTrue(leases.take(Display.DEFAULT_DISPLAY))
            assertNull(tasks.held())
            tasks.send("open mail")
            runCurrent()
            assertEquals("the slot is free", listOf("open mail"), phone.run.followups)
            assertFalse("the call keeps its lease", displayFree())
        }

    @Test
    fun anotherProblemStaysWhenTheHoldIsClosed() =
        runTest {
            val tasks = controller { throw TaskUnavailableException(TaskProblem.NO_MODEL) }
            tasks.send("open mail")
            runCurrent()
            checkNotNull(tasks.held()).close()
            assertEquals(TaskProblem.NO_MODEL, tasks.view.value.problem)
        }

    private companion object {
        val PC = TaskId("test-pc-1")
    }
}
