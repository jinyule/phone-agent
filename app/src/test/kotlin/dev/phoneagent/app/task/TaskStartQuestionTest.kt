package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceUnavailableReason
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The chat's side of a question before a task starts: shown while it waits, answered from the chat
 * or cancelled by Stop; a cancelled start makes no task, drops the commands sent meanwhile (when
 * Stop cancelled it, those sent before the stop only) and gives the first one back. Where a task
 * runs is shown while it runs on the main display.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class TaskStartQuestionTest {
    private val questions = StartQuestions()
    private val made = mutableListOf<FakeTask>()
    private val reason = SurfaceUnavailableReason.PRIVILEGE_NOT_READY
    private val ask = StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL), reason)
    private var plan: SurfacePlan = SurfacePlan.Main(reason)

    /** Tasks whose launcher asks [ask] before each start, as the app's does for want of an agent display. */
    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope, questions) { _, _ ->
            if (questions.ask(ask) == StartOption.CANCEL) throw StartCancelledException()
            FakeTask(plan = plan).also(made::add).started
        }

    @Test
    fun aQuestionIsShownWhileItWaitsAndContinuingStartsTheTaskWithTheCommand() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            val asked = tasks.view.value

            val taken = tasks.answerStart(1, StartOption.CONTINUE)
            runCurrent()

            assertEquals(StartQuestion(1, ask), asked.question)
            assertTrue("Stop is offered while it waits", asked.stoppable)
            assertTrue(taken)
            assertEquals(listOf("a"), made.single().run.followups)
            assertNull(tasks.view.value.question)
            assertEquals(SurfacePlan.Main(reason), tasks.view.value.mainDisplay)
        }

    /** Nothing is done until the answer, and the slot is the waiting start's: the computer gets none. */
    @Test
    fun whileItsQuestionWaitsTheStartIsToldAsWaitingForTheUserAndTheComputerFindsThePhoneBusy() =
        runTest(timeout = 10.seconds) {
            val tasks = controller()
            tasks.serve(FakeExternal())
            tasks.send("a")
            runCurrent()

            val computers = async { tasks.run("open settings", TaskOptions()) }
            runCurrent()
            val waiting = tasks.view.value
            tasks.answerStart(1, StartOption.CONTINUE)
            runCurrent()

            assertEquals(TaskStatus.WAITING_ANSWER, waiting.status)
            assertTrue("answered at once", computers.isCompleted)
            assertEquals(RunStart.Busy, computers.await())
            assertEquals("answered, the command is at work", TaskStatus.WORKING, tasks.view.value.status)
        }

    @Test
    fun aCancelledStartMakesNoTaskDropsTheCommandsSentMeanwhileAndGivesTheFirstBack() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            tasks.send("b")
            runCurrent()

            tasks.answerStart(1, StartOption.CANCEL)
            runCurrent()
            val cancelled = tasks.view.value
            tasks.send("c")
            runCurrent()

            assertEquals(emptyList<FakeTask>(), made)
            assertEquals(TaskView(unsent = Unsent(listOf("a"), given = 1)), cancelled)
            assertEquals("kept until the composer takes it", listOf("a"), tasks.view.value.unsent.commands)
            assertEquals(listOf("a"), tasks.takeUnsent())
            assertEquals("taken once", emptyList<String>(), tasks.takeUnsent())
            assertEquals(
                "the next command asks again",
                2L,
                tasks.view.value.question
                    ?.id,
            )
        }

    @Test
    fun stopWhileAQuestionWaitsCancelsTheStart() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()

            tasks.stop()
            runCurrent()

            assertEquals(emptyList<FakeTask>(), made)
            assertEquals(TaskView(unsent = Unsent(listOf("a"), given = 1)), tasks.view.value)
        }

    @Test
    fun aStopBeforeTheFirstQuestionCancelsTheStartAndTheNextCommandStartsAfresh() =
        runTest(timeout = 10.seconds) {
            val prepared = CompletableDeferred<Unit>()
            val tasks =
                TaskController(backgroundScope, questions) { _, _ ->
                    prepared.await()
                    if (questions.ask(ask) == StartOption.CANCEL) throw StartCancelledException()
                    FakeTask(plan = plan).also(made::add).started
                }
            tasks.send("a")
            runCurrent()
            val beforeStop = tasks.view.value

            tasks.stop()
            prepared.complete(Unit)
            runCurrent()
            val afterStop = tasks.view.value
            tasks.send("b")
            runCurrent()
            val next = tasks.view.value.question
            next?.let { tasks.answerStart(it.id, StartOption.CONTINUE) }
            runCurrent()

            assertTrue(beforeStop.starting)
            assertNull("not asked yet", beforeStop.question)
            assertEquals(
                "no question left to answer; the command comes back",
                TaskView(unsent = Unsent(listOf("a"), given = 1)),
                afterStop,
            )
            assertEquals("the next start asks", ask, next?.ask)
            assertEquals("and goes on", listOf(listOf("b")), made.map { it.run.followups })
        }

    /**
     * A start that asks nothing (one on an agent display) and is stopped while it prepares; "b", sent after
     * the stop and before the start ends, starts the next task. The launcher checks the start goes
     * on before its session, as the app's does.
     */
    @Test
    fun aCommandSentAfterAStopThatCancelsTheStartStartsTheNextTask() =
        runTest(timeout = 10.seconds) {
            val prepared = CompletableDeferred<Unit>()
            var starts = 0
            val tasks =
                TaskController(backgroundScope, questions) { _, _ ->
                    if (++starts == 1) prepared.await()
                    questions.ensureGoing()
                    FakeTask(plan = SurfacePlan.Main(reason = null)).also(made::add).started
                }
            tasks.send("a")
            runCurrent()
            tasks.stop()
            tasks.send("b")
            runCurrent()

            prepared.complete(Unit)
            runCurrent()

            assertEquals("b goes to the next task", listOf(listOf("b")), made.map { it.run.followups })
            assertEquals("a, whose start the stop cancelled, comes back", listOf("a"), tasks.view.value.unsent.commands)
        }

    @Test
    fun anAnswerToAQuestionNoLongerAskedIsRefused() =
        runTest {
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            tasks.answerStart(1, StartOption.CONTINUE)
            runCurrent()

            assertFalse(tasks.answerStart(1, StartOption.CANCEL))
            assertFalse(tasks.answerStart(2, StartOption.CONTINUE))
            assertEquals(1, made.size)
        }

    @Test
    fun theMainDisplayIsShownWhileTheTaskRunsThereAndNotOnAnAgentDisplay() =
        runTest {
            val source = FakeSource()
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            val tasks = controller()
            tasks.send("a")
            runCurrent()
            tasks.answerStart(1, StartOption.CONTINUE)
            runCurrent()
            val onMain = tasks.view.value.mainDisplay
            finish(made.single(), tasks)
            val afterNewTask = tasks.view.value.mainDisplay

            plan = DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler)).plan(TaskId("t2"))
            tasks.send("b")
            runCurrent()
            tasks.answerStart(2, StartOption.CONTINUE)
            runCurrent()

            assertEquals(SurfacePlan.Main(reason), onMain)
            assertNull(afterNewTask)
            assertTrue(made[1].plan is SurfacePlan.Agent)
            assertNull(tasks.view.value.mainDisplay)
        }

    /** Ends [task]'s turn and forgets it, as "new task" does. */
    private fun TestScope.finish(
        task: FakeTask,
        tasks: TaskController,
    ) {
        task.append(TurnStarted(1))
        task.append(command("a"))
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        runCurrent()
        tasks.newTask()
        runCurrent()
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        runCurrent()
    }
}
