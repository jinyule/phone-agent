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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A server that closes to start anew for the same computer keeps the task that computer started
 * for the next server served for it ([TaskController.serve] with the computer named); anything
 * else lets it go as a server's closing does.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class KeptRunTaskTest {
    private val computer = FakeTask(id = RUN)
    private val tool = FakeTask(id = PC)
    private val external = FakeExternal()
    private var startGate: CompletableDeferred<Unit>? = null

    /** A controller served [external] for [ONE]. */
    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, _ ->
            startGate?.await()
            computer.started
        }.also {
            assertNull("nothing was served before", it.serve(external, ONE))
            runCurrent()
        }

    /** A task the computer started in [tasks], its command handed and at work. */
    private fun TestScope.started(tasks: TaskController) {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        assertTrue(call.getCompleted() is RunStart.Started)
        assertTrue(tasks.view.value.busy)
    }

    /** [tasks] after its server closed to start anew for [ONE], keeping the task [started]. */
    private fun TestScope.kept(): TaskController {
        val tasks = controller()
        started(tasks)
        assertNull("nothing to wait for", tasks.serve(null, ONE))
        runCurrent()
        return tasks
    }

    /** Lets the run stopped for the server's closing record its stop, as the closing waits for. */
    private fun TestScope.stoppedAsClosed() {
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        runCurrent()
    }

    @Test
    fun aServerStartedAnewForTheSameComputerFindsTheTaskStillAtWork() =
        runTest {
            val tasks = kept()
            assertEquals("not stopped", emptyList<StopCause>(), computer.run.stops)
            assertEquals("still the computer's", TaskOrigin.RUN, tasks.view.value.origin)

            assertNull("nothing to let go", tasks.serve(FakeExternal(), ONE))
            runCurrent()
            assertEquals(RUN, tasks.find(RUN)?.id)
            assertEquals(emptyList<StopCause>(), computer.run.stops)
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
        }

    @Test
    fun aServerForAnotherComputerLetsTheKeptTaskGoBeforeItIsServed() =
        runTest {
            val tasks = kept()

            val closing = checkNotNull(tasks.serve(FakeExternal(), TWO)) { "the kept task let go" }
            assertNull("found no more at once", tasks.find(RUN))
            runCurrent()
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            stoppedAsClosed()
            assertTrue(closing.isCompleted)
        }

    @Test
    fun noServerAfterTheKeptTaskLetsItGo() =
        runTest {
            val tasks = kept()

            val closing = checkNotNull(tasks.serve(null)) { "the kept task let go" }
            assertNull(tasks.find(RUN))
            runCurrent()
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            stoppedAsClosed()
            assertTrue(closing.isCompleted)
            assertNull("let go once", tasks.serve(FakeExternal(), ONE))
            runCurrent()
            assertNull(tasks.find(RUN))
        }

    @Test
    fun aServerClosingToStartAnewForAnotherComputerKeepsNothing() =
        runTest {
            val tasks = controller()
            started(tasks)

            assertNotNull("the server before closed", tasks.serve(null, TWO))
            assertNull(tasks.find(RUN))
            runCurrent()
            stoppedAsClosed()
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        }

    @Test
    fun theUsersStopOfTheKeptTaskMakesItThePhonesOwnWhichTheNextServerDoesNotFind() =
        runTest {
            val tasks = kept()

            tasks.stop()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertNull("found no more", tasks.find(RUN))
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertNull("nothing kept to let go", tasks.serve(FakeExternal(), ONE))
            runCurrent()
            assertNull(tasks.find(RUN))
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertEquals("stopped once", listOf(StopCause.USER), computer.run.stops)
        }

    @Test
    fun onceTakenUpTheUsersStopPausesTheComputerAsForAnyTaskItStarted() =
        runTest {
            val tasks = kept()
            val next = FakeExternal()
            tasks.serve(next, ONE)
            runCurrent()

            tasks.stop()
            runCurrent()
            assertEquals("the computer paused", 1, next.pauses)
            assertEquals("still the computer's", TaskOrigin.RUN, tasks.view.value.origin)
            assertEquals(RUN, tasks.find(RUN)?.id)
        }

    @Test
    fun theComputersToolTaskIsNotKept() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(PC, tool))
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertNotNull(tasks.find(PC))

            tasks.serve(null, ONE)
            runCurrent()
            assertNull(tasks.find(PC))
            tasks.serve(FakeExternal(), ONE)
            runCurrent()
            assertNull("the next server does not find it", tasks.find(PC))
        }

    @Test
    fun aTaskTheComputerDoesNotFollowIsNotKept() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            tasks.closing()
            startGate?.complete(Unit)
            runCurrent()
            assertTrue(call.getCompleted() is RunStart.Started)
            assertNull("not followed", tasks.find(RUN))
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)

            tasks.serve(null, ONE)
            runCurrent()
            assertEquals("the phone's own", TaskOrigin.CHAT, tasks.view.value.origin)
        }
}

private val RUN = TaskId("run-1")
private val PC = TaskId("pc-1")
private const val ONE = "computer-one"
private const val TWO = "computer-two"
