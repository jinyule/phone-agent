package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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

/** What the server closing asks of the slot: the computer's tasks end with it. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class ServerClosedTest {
    private val phone = FakeTask()
    private val computer = FakeTask(id = RUN)
    private val tool = FakeTask(id = PC)
    private val external = FakeExternal()
    private var startGate: CompletableDeferred<Unit>? = null

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, options ->
            startGate?.await()
            if (options == TaskOptions()) phone.started else computer.started
        }.also {
            assertNull("nothing was served before", it.serve(external))
            runCurrent()
        }

    /** A task the computer started in [tasks], its command handed. */
    private fun TestScope.started(tasks: TaskController): TrackedTask {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        return (call.getCompleted() as RunStart.Started).task
    }

    @Test
    fun aTaskTheComputerStartedThatWorksStopsAndBecomesThePhonesOwn() =
        runTest {
            val tasks = controller()
            started(tasks)
            assertTrue(tasks.view.value.busy)

            val closing = requireNotNull(tasks.serve(null)) { "the server before closed" }
            assertNull("found no more at once", tasks.find(RUN))
            runCurrent()
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertFalse("until its stop is recorded", closing.isCompleted)

            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertTrue(closing.isCompleted)
            assertNull(tasks.find(RUN))
        }

    @Test
    fun aTaskTheComputerStartedWithoutWorkIsLeftAloneButNotFound() =
        runTest {
            val tasks = controller()
            started(tasks)
            computer.append(TurnStarted(1))
            computer.append(command("open settings"))
            computer.append(TurnEnded(1, TurnEndReason.COMPLETED))
            computer.run.phase.value = Phase.Done
            runCurrent()
            assertFalse(tasks.view.value.busy)

            val closing = tasks.serve(null)
            runCurrent()
            assertTrue(closing?.isCompleted == true)
            assertEquals(emptyList<StopCause>(), computer.run.stops)
            assertNull(tasks.find(RUN))
            assertEquals("the phone's own now", TaskOrigin.CHAT, tasks.view.value.origin)

            tasks.send("now open mail")
            runCurrent()
            assertEquals("a command continues it", listOf("open settings", "now open mail"), computer.run.followups)
        }

    @Test
    fun theNextServerFindsNoTaskOfTheOneBefore() =
        runTest {
            val tasks = controller()
            started(tasks)
            tasks.serve(null)
            runCurrent()
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()

            assertNull("nothing was served", tasks.serve(FakeExternal()))
            runCurrent()
            assertNull(tasks.find(RUN))
        }

    @Test
    fun aServerThatReplacesAnotherClosesIt() =
        runTest {
            val tasks = controller()
            started(tasks)
            assertNotNull("the server before closed", tasks.serve(FakeExternal()))
            runCurrent()
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            assertNull(tasks.find(RUN))
        }

    @Test
    fun aTaskStartedForAServerThatClosedMeanwhileIsNotFoundAndStops() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertTrue("opening", tasks.view.value.starting)

            val closing = tasks.serve(null)
            runCurrent()
            startGate?.complete(Unit)
            runCurrent()
            assertTrue(call.getCompleted() is RunStart.Started)
            assertNull(tasks.find(RUN))
            assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
            computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertTrue(closing?.isCompleted == true)
        }

    @Test
    fun aCommandSentBeforeTheServerClosedIsKept() =
        runTest {
            val tasks = controller()
            started(tasks)
            computer.append(TurnStarted(1))
            computer.append(command("open settings"))
            computer.run.phase.value = Phase.Running(1, 1)
            runCurrent()

            tasks.send("open mail")
            tasks.serve(null)
            runCurrent()
            assertEquals("the command stopped it first", listOf(StopCause.USER), computer.run.stops)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals("and went to a new task", listOf("open mail"), phone.run.followups)
        }

    @Test
    fun aCommandThatWaitsBehindTheClosingIsKeptForTheTaskNowThePhones() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            tasks.serve(null)
            tasks.send("open mail")
            runCurrent()
            startGate?.complete(Unit)
            runCurrent()
            assertTrue(call.isCompleted)
            val first = computer.runs.first()
            assertEquals(listOf(StopCause.SERVER_CLOSED), first.stops)

            first.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertEquals(2, computer.runs.size)
            assertEquals("its next run takes it", listOf("open mail"), computer.run.followups)
        }

    @Test
    fun theComputersToolTaskIsFoundNoMoreAndLeftToTheServer() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(PC, tool))
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertNotNull(tasks.find(PC))

            tasks.serve(null)
            runCurrent()
            assertNull(tasks.find(PC))
            assertEquals("its server ends it", emptyList<StopCause>(), tool.run.stops)
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
        }

    @Test
    fun theFirstServerServedClosesNothingAndItsToolTaskIsFound() =
        runTest {
            val tasks = TaskController(backgroundScope) { _, _ -> phone.started }
            assertNull("nothing closed", tasks.serve(external))
            runCurrent()
            assertTrue(tasks.claimForClient(PC, tool))
            assertNotNull(tasks.find(PC))
        }

    @Test
    fun withNoServerServedTheComputerIsToldTheSlotIsTaken() =
        runTest {
            val tasks = controller()
            tasks.serve(null)
            runCurrent()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertEquals(RunStart.Busy, call.getCompleted())
            assertTrue("nothing opened", computer.run.followups.isEmpty())
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        }
}

private val RUN = TaskId("run-1")
private val PC = TaskId("pc-1")
