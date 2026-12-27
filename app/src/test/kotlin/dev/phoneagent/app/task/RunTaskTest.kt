package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/** A task the computer starts (`task_run`): when the slot lets it, how it opens, and what it is told. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, UnconfinedTestDispatcher
@RunWith(AndroidJUnit4::class)
class RunTaskTest {
    private val phone = FakeTask()
    private val computers = ArrayDeque(listOf(FakeTask(id = TaskId("run-1")), FakeTask(id = TaskId("run-2"))))
    private val tool = FakeTask(id = TaskId("pc-1"))
    private val external = FakeExternal()

    /** What each start was asked for. */
    private val options = mutableListOf<TaskOptions>()
    private var startGate: CompletableDeferred<Unit>? = null
    private var startFailure: Exception? = null
    private val asked = TaskOptions(unattended = true, maxSteps = 3)

    /** What a task the computer asked for with [asked] opens with: unplanned, on the main display. */
    private val opensAs = asked.copy(planned = false)

    /** A controller whose chat tasks are [phone] and whose tasks for the computer come from [computers]. */
    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, opened ->
            options += opened
            startGate?.await()
            startFailure?.let { failure -> throw failure }
            if (opened == TaskOptions()) phone.started else computers.removeFirst().started
        }.also {
            it.serve(external)
            runCurrent()
        }

    /** [tasks.run] with [asked], which must be over without virtual time passing. */
    private fun TestScope.runNow(
        tasks: TaskController,
        command: String = "open settings",
    ): RunStart {
        val call = async { tasks.run(command, asked) }
        runCurrent()
        assertTrue("answered without waiting", call.isCompleted)
        return call.getCompleted()
    }

    /** The phone's task done with its first command. */
    private fun TestScope.phoneTaskDone(tasks: TaskController) {
        tasks.send("open mail")
        runCurrent()
        phone.append(TurnStarted(1))
        phone.append(command("open mail"))
        phone.append(TurnEnded(1, TurnEndReason.COMPLETED))
        phone.run.phase.value = Phase.Done
        runCurrent()
        assertFalse(tasks.view.value.busy)
    }

    @Test
    fun theTaskOpensWithWhatTheComputerAskedForIsShownAndTakesTheCommand() =
        runTest {
            val tasks = controller()
            val computer = computers.first()
            val started = runNow(tasks) as RunStart.Started

            assertEquals(listOf(opensAs), options)
            assertEquals(TaskId("run-1"), started.task.id)
            assertEquals(listOf("open settings"), computer.run.followups)
            assertEquals(
                TaskView(
                    ChatState.of(computer.log, Phase.Idle),
                    handed = 1,
                    mainDisplay = SurfacePlan.Main(reason = null),
                    task = TaskId("run-1"),
                    origin = TaskOrigin.RUN,
                    started = 1,
                ),
                tasks.view.value,
            )
            assertTrue(tasks.view.value.busy)
        }

    @Test
    fun whileTheChatsTaskHasWorkTheComputerIsToldTheSlotIsTaken() =
        runTest {
            val tasks = controller()
            tasks.send("open mail")
            runCurrent()
            phone.append(TurnStarted(1))
            phone.append(command("open mail"))
            phone.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertTrue(tasks.view.value.busy)

            assertEquals(RunStart.Busy, runNow(tasks))
            assertEquals(listOf(TaskOptions()), options)
            assertEquals(emptyList<StopCause>(), phone.run.stops)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        }

    @Test
    fun aTaskRunOnceTheComputerIsPausedLeavesTheTaskShownAlone() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)
            val shown = tasks.view.value

            external.paused = true
            assertEquals(RunStart.Busy, runNow(tasks))
            assertEquals("the phone's task does not give way", emptyList<StopCause>(), phone.run.stops)
            assertEquals(shown, tasks.view.value)
            assertEquals(emptyList<Phase>(), phone.closes)
        }

    @Test
    fun whileATaskTheComputerStartedHasWorkTheNextIsToldTheSlotIsTaken() =
        runTest {
            val tasks = controller()
            runNow(tasks)

            assertEquals(RunStart.Busy, runNow(tasks, "open mail"))
            assertEquals(listOf(opensAs), options)
        }

    @Test
    fun whileARunIsBeingOpenedTheComputerIsToldTheSlotIsTaken() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            tasks.send("open mail")
            runCurrent()
            assertTrue(tasks.view.value.starting)

            assertEquals(RunStart.Busy, runNow(tasks))
            startGate?.complete(Unit)
            runCurrent()
            assertEquals(listOf(TaskOptions()), options)
        }

    @Test
    fun whileTheControllerIsBusyWithItsLockTheComputerIsToldTheSlotIsTakenAtOnce() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)
            tasks.newTask()
            runCurrent()
            assertEquals("the done task is stopped and waited for", listOf(StopCause.USER), phone.run.stops)

            assertEquals(RunStart.Busy, runNow(tasks))
            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(listOf(TaskOptions()), options)
            assertTrue("then it starts", runNow(tasks) is RunStart.Started)
        }

    @Test
    fun whileACommandIsOnItsWayTheComputerIsToldTheSlotIsTaken() =
        runTest {
            val tasks = controller()
            val call = async(start = CoroutineStart.UNDISPATCHED) { tasks.run("open settings", asked) }
            tasks.send("open maps")
            assertEquals(1, tasks.view.value.queued)
            runCurrent()

            assertEquals(RunStart.Busy, call.getCompleted())
            assertEquals(listOf(TaskOptions()), options)
            assertEquals(listOf("open maps"), phone.run.followups)
        }

    @Test
    fun whileACommandIsOnItsWayPastTheComputersEndedToolTaskTheComputerIsToldTheSlotIsTaken() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.run.id, tool))
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Done
            runCurrent()
            val call = async(start = CoroutineStart.UNDISPATCHED) { tasks.run("open settings", asked) }
            tasks.send("open maps")
            runCurrent()

            assertTrue("answered without waiting", call.isCompleted)
            assertEquals(RunStart.Busy, call.getCompleted())
            assertEquals(emptyList<TaskOptions>(), options)
        }

    @Test
    fun whileTheComputersToolTaskIsOpenItIsToldToEndItFirst() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.run.id, tool))
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Running(1, 1)
            external.open = tool.run.id
            runCurrent()

            assertEquals(RunStart.ClientBusy(TaskId("pc-1")), runNow(tasks))
            assertEquals(emptyList<StopCause>(), tool.run.stops)
            assertEquals(0, external.pauses)
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
            assertTrue(options.isEmpty())
        }

    @Test
    fun whileTheLatestRunOfTheServerBeforeHasNotStoppedTheComputerIsToldTheSlotIsTaken() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.run.id, tool))
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            tasks.serve(FakeExternal())
            runCurrent()

            assertEquals(RunStart.Busy, runNow(tasks))
            assertEquals("the run before is left to its server", emptyList<StopCause>(), tool.run.stops)
            assertTrue(options.isEmpty())

            tool.run.phase.value = Phase.Stopped(StopCause.SHUTDOWN)
            runCurrent()
            assertTrue("once it stopped", runNow(tasks) is RunStart.Started)
            assertEquals(listOf(opensAs), options)
        }

    @Test
    fun theComputersToolTaskThatEndedGivesWayWithoutPausingTheComputer() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(tool.run.id, tool))
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Done
            runCurrent()

            val call = async { tasks.run("open settings", asked) }
            runCurrent()
            assertEquals("its idle run is stopped", listOf(StopCause.USER), tool.run.stops)
            assertFalse("and waited for", call.isCompleted)
            tool.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals(0, external.pauses)
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
        }

    @Test
    fun theChatsTaskWithoutWorkGivesWayAsForANewTask() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)

            val call = async { tasks.run("open settings", asked) }
            runCurrent()
            assertEquals(listOf(StopCause.USER), phone.run.stops)
            assertFalse("waits for the stopped run", call.isCompleted)
            assertEquals(listOf(TaskOptions()), options)
            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            val started = call.getCompleted() as RunStart.Started
            assertEquals(TaskId("run-1"), started.task.id)
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
            assertEquals(0, external.pauses)
        }

    @Test
    fun aStopWhileItOpensStopsItOnceOpenAndDropsTheCommand() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            val computer = computers.first()
            var atReturn: Phase? = null
            // Resumed as the run returns, before anything else the controller has queued runs.
            val call =
                async(UnconfinedTestDispatcher(testScheduler)) {
                    tasks.run("open settings", asked).also { atReturn = (it as? RunStart.Started)?.task?.phase?.value }
                }
            runCurrent()
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
            assertTrue(tasks.view.value.starting)

            tasks.stop()
            startGate?.complete(Unit)
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            val started = call.getCompleted() as RunStart.Started
            assertEquals(emptyList<String>(), computer.run.followups)
            assertEquals("already as the run returned", Phase.Stopped(StopCause.USER), atReturn)
            assertEquals(Phase.Stopped(StopCause.USER), started.task.phase.value)
            assertFalse(tasks.view.value.busy)
        }

    @Test
    fun cancelledWhileItOpensTheTaskStillStartsWholeAndTheSlotGoesOn() =
        runTest {
            startGate = CompletableDeferred()
            val tasks = controller()
            val computer = computers.first()
            val call = async { tasks.run("open settings", asked) }
            runCurrent()
            assertTrue(tasks.view.value.starting)

            call.cancel()
            runCurrent()
            assertTrue("held in the launcher", tasks.view.value.starting)
            startGate?.complete(Unit)
            runCurrent()
            assertTrue(call.isCancelled)
            assertEquals("the task started and took its command", listOf("open settings"), computer.run.followups)
            assertFalse(tasks.view.value.starting)
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
            val shown = tasks.find(TaskId("run-1"))
            assertEquals(TaskId("run-1"), shown?.id)

            tasks.stop()
            assertEquals("the controller is not stuck", listOf(StopCause.USER), computer.run.stops)
        }

    @Test
    fun aTaskThatCannotOpenIsReportedToTheComputerAndTheChatShowsNone() =
        runTest {
            startFailure = TaskUnavailableException(TaskProblem.KEY_MISSING)
            val tasks = controller()
            assertEquals(RunStart.Unavailable(TaskProblem.KEY_MISSING), runNow(tasks))
            assertEquals(TaskView(), tasks.view.value)

            startFailure = IOException("disk full")
            assertEquals(RunStart.Unavailable(TaskProblem.STORAGE), runNow(tasks))
            assertEquals(TaskView(), tasks.view.value)
            assertNull(tasks.find(TaskId("run-1")))
        }

    @Test
    fun aCommandOnThePhoneStopsTheComputersTaskAndStartsOneOfThePhonesOwn() =
        runTest {
            val tasks = controller()
            val computer = computers.first()
            val started = runNow(tasks) as RunStart.Started

            tasks.send("open mail")
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertEquals("the command waits for the stopped run", listOf("open settings"), computer.run.followups)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            assertEquals(listOf(opensAs, TaskOptions()), options)
            assertEquals(listOf("open mail"), phone.run.followups)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertNull(tasks.find(started.task.id))
            assertEquals(0, external.pauses)
        }

    @Test
    fun aTaskTheComputerStartedHoldsTheSlotAgainstTheComputersToolTaskOnlyWhileItHasWork() =
        runTest {
            val tasks = controller()
            val computer = computers.first()
            runNow(tasks)
            assertFalse(tasks.claimForClient(tool.run.id, tool))

            computer.append(TurnStarted(1))
            computer.append(command("open settings"))
            computer.append(TurnEnded(1, TurnEndReason.COMPLETED))
            computer.run.phase.value = Phase.Done
            runCurrent()
            assertTrue(tasks.claimForClient(tool.run.id, tool))
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertSame(tool, tasks.find(TaskId("pc-1"))?.session)
        }

    /** A command given back to the chat's composer before a task the computer starts. */
    private fun TestScope.givenBack(tasks: TaskController) {
        phoneTaskDone(tasks)
        phone.run.phase.value = Phase.Stopped(StopCause.USER)
        phone.resumeFailure = SessionBusyException("the run before still writes the log")
        tasks.send("go on")
        runCurrent()
        assertEquals(listOf("go on"), tasks.view.value.unsent.commands)
    }

    @Test
    fun commandsGivenBackStayForTheComposerWhenATaskTheComputerAskedForOpens() =
        runTest {
            val tasks = controller()
            givenBack(tasks)

            assertTrue(runNow(tasks) is RunStart.Started)
            assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
            assertEquals(listOf("go on"), tasks.view.value.unsent.commands)
            assertEquals(listOf("go on"), tasks.takeUnsent())
        }

    @Test
    fun commandsGivenBackStayForTheComposerWhenATaskTheComputerAskedForCannotOpen() =
        runTest {
            val tasks = controller()
            givenBack(tasks)
            startFailure = TaskUnavailableException(TaskProblem.KEY_MISSING)

            assertEquals(RunStart.Unavailable(TaskProblem.KEY_MISSING), runNow(tasks))
            assertEquals(listOf("go on"), tasks.view.value.unsent.commands)
            assertEquals(listOf("go on"), tasks.takeUnsent())
        }
}
