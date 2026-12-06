package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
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
import kotlin.time.Duration.Companion.seconds

/**
 * The computer's tool task between taking the slot and its run being shown: the slot is its own,
 * so a `task_run` is told it is taken, also as the task is published while `task_run` looks; a
 * tool task that does not open gives it back, keeping the phone's commands on their way and those
 * given back for the composer. No tool task takes it once the user asked to pause the computer.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class ClaimedSlotTest {
    private val tool = FakeTask(id = TaskId("test-tool"))
    private val other = FakeTask(id = TaskId("test-other-tool"))
    private val commanded = FakeTask(id = TaskId("test-run"))
    private val external = FakeExternal()

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, _ -> commanded.started }.also {
            it.serve(external)
            runCurrent()
        }

    /** The computer's `task_run` in [tasks], as it is answered. */
    private fun TestScope.run(tasks: TaskController): RunStart {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        return call.getCompleted()
    }

    @Test
    fun aToolTaskThatTookTheSlotAndIsNotOpenYetKeepsItFromTaskRun() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            external.opening = true
            assertTrue(tasks.claimForClient(tool.id, tool))

            assertEquals(RunStart.Busy, run(tasks))
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
            assertEquals("nothing opened for task_run", emptyList<String>(), commanded.run.followups)
            assertNotNull("the computer finds its tool task", tasks.find(tool.id))

            // ClientTasks.open publishes the task: open, its run shown, its call working.
            external.open = tool.id
            external.latest.value = tool.run
            external.working.value = true
            external.opening = false
            tool.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertEquals(RunStart.ClientBusy(tool.id), run(tasks))
            assertEquals(emptyList<StopCause>(), tool.run.stops)

            tasks.stop()
            runCurrent()
            assertEquals("the phone stops it by pausing the computer", 1, external.pauses)
            assertEquals(listOf(StopCause.USER), tool.run.stops)
        }

    @Test
    fun aToolTaskPublishedWhileTaskRunLooksAtTheSlotKeepsIt() =
        runTest(timeout = 10.seconds) {
            // ClientTasks.open publishes the task as task_run reads it: open first, opening over last.
            val publishing =
                object : ExternalTasks by external {
                    override val open: TaskId?
                        get() {
                            val read = external.open
                            external.open = tool.id
                            external.latest.value = tool.run
                            external.opening = false
                            return read
                        }
                }
            val tasks = TaskController(backgroundScope) { _, _ -> commanded.started }
            tasks.serve(publishing)
            runCurrent()
            external.opening = true
            assertTrue(tasks.claimForClient(tool.id, tool))
            tool.run.phase.value = Phase.Running(1, 1)
            runCurrent()

            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertEquals("the tool task is not stopped", emptyList<StopCause>(), tool.run.stops)
            assertEquals("still opening when task_run looked", RunStart.Busy, call.getCompleted())
            assertEquals(emptyList<String>(), commanded.run.followups)
        }

    @Test
    fun aToolTaskBeingOpenedBeforeItTookTheSlotKeepsItFromTaskRunToo() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            external.opening = true

            assertEquals(RunStart.Busy, run(tasks))
            assertEquals(emptyList<String>(), commanded.run.followups)
        }

    @Test
    fun aToolTaskThatDoesNotOpenGivesTheSlotBackForTaskRun() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            external.opening = true
            assertTrue(tasks.claimForClient(tool.id, tool))

            tasks.withdraw(tool.id)
            external.opening = false
            runCurrent()
            assertNull("found no more", tasks.find(tool.id))
            assertEquals(TaskView(), tasks.view.value)
            assertEquals("closed", 1, tool.closes.size)

            val started = run(tasks)
            assertTrue("started: $started", started is RunStart.Started)
            assertEquals(listOf("open settings"), commanded.run.followups)
        }

    @Test
    fun aCommandSentRightAfterAWithdrawalStaysCountedAndGoesToTheNewTask() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.id, tool))

            tasks.withdraw(tool.id)
            tasks.send("open mail")
            assertEquals("counted before the withdrawal is done", 1, tasks.view.value.queued)
            runCurrent()
            assertEquals(listOf("open mail"), commanded.run.followups)
            assertEquals("counted once and given", 0, tasks.view.value.queued)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertEquals("the phone's command pauses nothing", 0, external.pauses)
            assertEquals("closed", 1, tool.closes.size)
        }

    @Test
    fun aWithdrawnTaskLeavesTheSlotToTheToolTaskThatTookItSince() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.id, tool))
            assertTrue("the slot taken anew before the withdrawal is done", tasks.claimForClient(other.id, other))

            tasks.withdraw(tool.id)
            runCurrent()
            assertNotNull(tasks.find(other.id))
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
            assertEquals(emptyList<Phase>(), other.closes)
        }

    @Test
    fun aWithdrawalOfATaskWhoseRunIsShownChangesNothing() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.id, tool))
            external.latest.value = tool.run
            runCurrent()

            tasks.withdraw(tool.id)
            runCurrent()
            assertNotNull(tasks.find(tool.id))
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
            assertEquals(emptyList<Phase>(), tool.closes)
        }

    @Test
    fun aToolTaskAskingForTheSlotOnceAPauseIsAskedForLeavesTheTaskShownAlone() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            tasks.send("open mail")
            runCurrent()
            commanded.append(TurnStarted(1))
            commanded.append(command("open mail"))
            commanded.append(TurnEnded(1, TurnEndReason.COMPLETED))
            commanded.run.phase.value = Phase.Done
            runCurrent()
            assertFalse(tasks.view.value.busy)

            // Asked for: told paused before the pause has gone through.
            external.paused = true
            assertFalse(tasks.claimForClient(tool.id, tool))
            assertEquals("the phone's idle task is not stopped", emptyList<StopCause>(), commanded.run.stops)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertNull(tasks.find(tool.id))

            external.paused = false
            assertTrue("allowed again, it takes the slot", tasks.claimForClient(tool.id, tool))
        }

    @Test
    fun aWithdrawalKeepsTheCommandsGivenBackForTheComposer() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            tasks.send("open mail")
            runCurrent()
            commanded.append(TurnStarted(1))
            commanded.append(command("open mail"))
            commanded.append(TurnEnded(1, TurnEndReason.COMPLETED))
            commanded.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            // The next run cannot open the log yet: the command is given back.
            commanded.resumeFailure = SessionBusyException("test-still-writing")
            tasks.send("go on")
            runCurrent()
            assertEquals(Unsent(listOf("go on"), given = 1), tasks.view.value.unsent)
            assertTrue(tasks.claimForClient(tool.id, tool))

            tasks.withdraw(tool.id)
            runCurrent()
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertEquals("kept, and counted as before", Unsent(listOf("go on"), given = 1), tasks.view.value.unsent)
        }
}
