package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionBusyException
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A computer's task in the phone's one task slot: taking it, showing it, and giving it up to the phone. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class ComputerTaskTest {
    private val pc = TaskId("test-pc-1")
    private val phone = FakeTask()
    private val computer = FakeTask(id = pc)
    private val external = FakeExternal()
    private var starts = 0
    private val prompt = PromptId("test-prompt-1")

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, _ ->
            starts++
            phone.started
        }.also {
            it.serve(external)
            runCurrent()
        }

    private suspend fun TaskController.claim(
        task: TaskId = pc,
        shown: TaskSession = computer,
    ): Boolean = claimForClient(task, shown)

    /** [tasks] with the computer's task in the slot, its first run published and shown. */
    private suspend fun TestScope.claimed(tasks: TaskController): FakeRuntime {
        assertTrue(tasks.claim())
        external.latest.value = computer.run
        computer.run.phase.value = Phase.Running(1, 1)
        runCurrent()
        return computer.run
    }

    /** [tasks] with the phone's task done with its first command. */
    private fun TestScope.phoneTaskDone(tasks: TaskController) {
        tasks.send("open settings")
        runCurrent()
        phone.append(TurnStarted(1))
        phone.append(command("open settings"))
        phone.append(TurnEnded(1, TurnEndReason.COMPLETED))
        phone.run.phase.value = Phase.Done
        runCurrent()
        assertFalse(tasks.view.value.busy)
    }

    @Test
    fun aComputersTaskTakesTheEmptySlotAndIsShown() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
            assertEquals(ChatState.of(computer.log, Phase.Running(1, 1)), tasks.view.value.chat)

            computer.append(TurnStarted(1))
            runCurrent()
            assertEquals(ChatState.of(computer.log, Phase.Running(1, 1)), tasks.view.value.chat)
            assertEquals(emptyList<String>(), run.followups)
            assertEquals(0, starts)
        }

    @Test
    fun theSlotIsTheComputersOnlyWhileThePhonesTaskHasNoWork() =
        runTest {
            val tasks = controller()
            tasks.send("open settings")
            assertFalse("a command on its way", tasks.claim())
            runCurrent()
            phone.append(TurnStarted(1))
            phone.append(command("open settings"))
            runCurrent()
            assertTrue(tasks.view.value.busy)
            assertFalse("a turn open", tasks.claim())

            phone.append(TurnEnded(1, TurnEndReason.COMPLETED))
            phone.run.phase.value = Phase.Done
            runCurrent()
            assertTrue("the phone's task is done", tasks.claim())
            assertEquals("the phone's idle task is stopped", listOf(StopCause.USER), phone.run.stops)
            assertEquals(TaskView(origin = TaskOrigin.COMPUTER), tasks.view.value)
        }

    @Test
    fun commandsGivenBackStayForTheComposerWhenAComputersTaskTakesTheSlot() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)
            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            phone.resumeFailure = SessionBusyException("the run before still writes the log")
            tasks.send("go on")
            runCurrent()
            assertEquals(listOf("go on"), tasks.view.value.unsent.commands)

            assertTrue(tasks.claim())
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
            assertEquals(listOf("go on"), tasks.view.value.unsent.commands)
            assertEquals(listOf("go on"), tasks.takeUnsent())
        }

    /**
     * The composer takes commands given back by their count; a count that went back after they were
     * taken could equal one it took at already, and the next command given back would wait unseen.
     */
    @Test
    fun theCountOfCommandsGivenBackOutlivesANewTaskAndAComputersTaskOnceTheyAreTaken() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)
            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            phone.resumeFailure = SessionBusyException("the run before still writes the log")
            tasks.send("go on")
            runCurrent()
            assertEquals(listOf("go on"), tasks.takeUnsent())
            val taken = Unsent(emptyList(), given = 1)
            assertEquals(taken, tasks.view.value.unsent)

            tasks.newTask()
            runCurrent()
            assertEquals("a new task", TaskView(unsent = taken), tasks.view.value)
            assertTrue(tasks.claim())
            assertEquals("a computer's task", TaskView(origin = TaskOrigin.COMPUTER, unsent = taken), tasks.view.value)
        }

    @Test
    fun thePhonesTaskTheSlotIsTakenFromIsClosedOnlyOnceItsRunHasStopped() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)
            assertTrue(tasks.claim())
            runCurrent()
            assertEquals(listOf(StopCause.USER), phone.run.stops)
            assertEquals("not while its run stops", emptyList<Phase>(), phone.closes)
            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals("once stopped", listOf<Phase>(Phase.Stopped(StopCause.USER)), phone.closes)
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
        }

    @Test
    fun theSlotIsNotTakenWhileTheControllerIsBusyWithItsLock() =
        runTest {
            val tasks = controller()
            phoneTaskDone(tasks)
            tasks.newTask()
            runCurrent()
            assertEquals("the done task is stopped and waited for", listOf(StopCause.USER), phone.run.stops)
            assertRefusedAtOnce(tasks)

            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertTrue(tasks.claim())
        }

    @Test
    fun theSlotIsNotTakenWhileARunIsBeingOpened() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val tasks =
                TaskController(backgroundScope) { _, _ ->
                    starts++
                    gate.await()
                    phone.started
                }
            tasks.serve(external)
            tasks.send("open settings")
            runCurrent()
            assertTrue(tasks.view.value.starting)
            assertRefusedAtOnce(tasks)
            gate.complete(Unit)
            runCurrent()
        }

    /**
     * Asks [tasks] for the slot while the controller holds its lock: the answer comes before
     * anything else runs (a claim never waits for the lock), and it is no.
     */
    private fun TestScope.assertRefusedAtOnce(tasks: TaskController) {
        val claim = async { tasks.claim() }
        runCurrent()
        assertTrue("answered while the lock is held", claim.isCompleted)
        assertFalse(claim.getCompleted())
    }

    @Test
    fun aComputersTaskHasWorkOnlyWhileItHasACall() =
        runTest {
            val tasks = controller()
            claimed(tasks)
            assertFalse("waiting for the computer's next call", tasks.view.value.busy)
            assertEquals(TaskStatus.IDLE, tasks.view.value.status)
            assertTrue("the computer can be stopped", tasks.view.value.stoppable)

            external.working.value = true
            runCurrent()
            assertTrue(tasks.view.value.busy)
            assertEquals(TaskStatus.WORKING, tasks.view.value.status)

            external.working.value = false
            runCurrent()
            assertFalse(tasks.view.value.busy)
        }

    @Test
    fun theComputersWorkIsNotThePhonesTasks() =
        runTest {
            val tasks = controller()
            external.working.value = true
            runCurrent()
            assertEquals(TaskView(), tasks.view.value)
            assertTrue("a call queued before the claim is shown", tasks.claim())
            assertTrue(tasks.view.value.working)
        }

    @Test
    fun theComputersPromptsAreAnsweredOnThePhone() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
            runCurrent()
            assertTrue(tasks.answer(prompt, UserReply.Approve))
            assertEquals(listOf(prompt to UserReply.Approve), run.answers)
        }

    @Test
    fun aNewRunOfTheComputersTaskIsShownAndRunsOfOthersAreNot() =
        runTest {
            val tasks = controller()
            claimed(tasks)
            val other = FakeRuntime(TaskId("test-pc-other"))
            external.latest.value = other
            runCurrent()
            assertTrue(tasks.answer(prompt, UserReply.Approve))
            assertEquals(emptyList<Any>(), other.answers)

            val next = FakeRuntime(pc)
            computer.runs += next
            external.latest.value = next
            runCurrent()
            tasks.answer(prompt, UserReply.Approve)
            assertEquals(listOf(prompt to UserReply.Approve), next.answers)
        }

    @Test
    fun stoppingTheComputersTaskPausesTheComputerAndLeavesTheRunToTheServer() =
        runTest {
            val tasks = controller()
            external.pauseStopsRun = false
            val run = claimed(tasks)
            tasks.stop()
            runCurrent()
            assertEquals(1, external.pauses)
            assertEquals(emptyList<StopCause>(), run.stops)

            tasks.stop(StopCause.SHUTDOWN)
            runCurrent()
            assertEquals(2, external.pauses)
            assertEquals(emptyList<StopCause>(), run.stops)
        }

    @Test
    fun aCommandsPauseOfTheComputerGoesThroughThoughTheUserAllowedTheComputerMeanwhile() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            external.pauseGate = CompletableDeferred()
            tasks.send("open settings")
            runCurrent()
            assertEquals("asked for as the phone takes over", 1, external.takeovers)
            assertEquals("the run is left alone until the computer is paused", emptyList<StopCause>(), run.stops)

            external.allow()
            checkNotNull(external.pauseGate).complete(Unit)
            runCurrent()
            assertTrue("the computer is paused before its run is stopped for the command", external.paused)
            assertEquals(StopCause.USER, run.stops.first())
        }

    @Test
    fun aStopsPauseOfTheComputerIsTakenBackWhenTheUserAllowsTheComputerMeanwhile() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            external.pauseGate = CompletableDeferred()
            tasks.stop()
            runCurrent()
            assertEquals(1, external.pauses)
            assertEquals("a stop is no take-over", 0, external.takeovers)

            external.allow()
            checkNotNull(external.pauseGate).complete(Unit)
            runCurrent()
            assertFalse(external.paused)
            assertEquals("nothing stops the run the user allowed again", emptyList<StopCause>(), run.stops)
        }

    @Test
    fun aCommandPausesTheComputerWaitsForItsRunAndGoesToANewTaskOfThePhones() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            tasks.send("open settings")
            runCurrent()
            assertEquals(1, external.pauses)
            assertEquals(StopCause.USER, run.stops.first())
            assertEquals("no task opens before the computer's run stops", 0, starts)
            assertTrue(tasks.view.value.busy)

            run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(1, starts)
            assertEquals(listOf("open settings"), phone.run.followups)
            assertEquals(emptyList<String>(), run.followups)
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            assertEquals(ChatState.of(phone.log, Phase.Idle), tasks.view.value.chat)
        }

    @Test
    fun aCommandStopsARunTheServerHadEndedAlready() =
        runTest {
            val tasks = controller()
            external.pauseStopsRun = false
            val run = claimed(tasks)
            run.phase.value = Phase.Done
            tasks.send("open settings")
            runCurrent()
            assertEquals(1, external.pauses)
            assertEquals(listOf(StopCause.USER), run.stops)
            run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(listOf("open settings"), phone.run.followups)
        }

    @Test
    fun aCommandWhileNoRunWasPublishedGoesToANewTask() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claim())
            tasks.send("open settings")
            runCurrent()
            assertEquals(1, external.pauses)
            assertEquals(listOf("open settings"), phone.run.followups)
        }

    @Test
    fun aNewTaskOnThePhonePausesTheComputerAndForgetsItsTask() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            tasks.newTask()
            runCurrent()
            assertEquals(1, external.pauses)
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)

            run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(TaskView(), tasks.view.value)
            assertFalse(tasks.answer(prompt, UserReply.Approve))
        }

    @Test
    fun aNewTaskOnThePhoneWaitsWhileTheComputersTaskHasACall() =
        runTest {
            val tasks = controller()
            claimed(tasks)
            external.working.value = true
            runCurrent()
            tasks.newTask()
            runCurrent()
            assertEquals(0, external.pauses)
            assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
        }

    @Test
    fun theNextComputersTaskTakesTheSlotFromTheOneThatEnded() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            run.phase.value = Phase.Done
            runCurrent()
            val next = FakeTask(id = TaskId("test-pc-2"))
            assertTrue(tasks.claim(TaskId("test-pc-2"), next))
            assertEquals(listOf(StopCause.USER), run.stops)
            external.latest.value = next.run
            runCurrent()
            next.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
            runCurrent()
            tasks.answer(prompt, UserReply.Approve)
            assertEquals(listOf(prompt to UserReply.Approve), next.run.answers)
        }
}
