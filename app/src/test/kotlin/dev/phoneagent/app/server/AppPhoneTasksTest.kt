package dev.phoneagent.app.server

import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TrackedTask
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskRunOutcome
import dev.phoneagent.core.protocol.TaskRunOutcome.Unavailable.Reason
import dev.phoneagent.core.protocol.TaskRunRequest
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The task-level tools' view of the app's task slot: what task_run asks of it, and the handles. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
class AppPhoneTasksTest {
    private val slot = RecordingSlot()
    private var refusing = false
    private val tasks = AppPhoneTasks(slot) { refusing }

    private fun request(
        unattended: Boolean = false,
        maxSteps: Int? = null,
    ) = TaskRunRequest("open settings", unattended, maxSteps)

    @Test
    fun theCommandAndTheComputersLimitGoToTheSlot() =
        runTest {
            tasks.run(request(maxSteps = 5))
            tasks.run(request())
            assertEquals(
                listOf("open settings" to TaskOptions(maxSteps = 5), "open settings" to TaskOptions()),
                slot.runs,
            )
        }

    @Test
    fun aTaskIsUnattendedWhenTheComputerAsksOrTheSettingsRefuseAsTheCallComes() =
        runTest {
            for (settingsRefuse in listOf(false, true)) {
                refusing = settingsRefuse
                for (computerAsks in listOf(false, true)) tasks.run(request(unattended = computerAsks))
            }
            assertEquals("settings x computer", listOf(false, true, true, true), slot.runs.map { it.second.unattended })
        }

    @Test
    fun aTakenSlotIsToldAsItIsTaken() =
        runTest {
            slot.start = RunStart.Busy
            val busy = tasks.run(request())
            slot.start = RunStart.ClientBusy(PC)
            val client = tasks.run(request())
            assertEquals(listOf(TaskRunOutcome.Busy, TaskRunOutcome.ClientBusy(PC)), listOf(busy, client))
        }

    @Test
    fun eachProblemOpeningTheTaskIsToldAsItsReason() =
        runTest {
            val told =
                TaskProblem.entries.map { problem ->
                    slot.start = RunStart.Unavailable(problem)
                    problem to tasks.run(request())
                }
            assertEquals(
                listOf(
                    TaskProblem.NO_MODEL to TaskRunOutcome.Unavailable(Reason.NO_MODEL),
                    TaskProblem.KEY_MISSING to TaskRunOutcome.Unavailable(Reason.KEY_MISSING),
                    TaskProblem.STORAGE to TaskRunOutcome.Unavailable(Reason.STORAGE),
                    TaskProblem.STILL_SAVING to TaskRunOutcome.Unavailable(Reason.UNEXPECTED),
                    TaskProblem.UNEXPECTED to TaskRunOutcome.Unavailable(Reason.UNEXPECTED),
                    TaskProblem.DISPLAY_LOST to TaskRunOutcome.Unavailable(Reason.UNEXPECTED),
                    TaskProblem.SIGNING_IN to TaskRunOutcome.Unavailable(Reason.UNEXPECTED),
                    TaskProblem.SIGN_IN_NEEDED to TaskRunOutcome.Unavailable(Reason.SIGN_IN_NEEDED),
                    TaskProblem.PLAN_DISABLED to TaskRunOutcome.Unavailable(Reason.SIGN_IN_NEEDED),
                    TaskProblem.SIGN_IN_UNREADABLE to TaskRunOutcome.Unavailable(Reason.UNEXPECTED),
                ),
                told,
            )
        }

    @Test
    fun aStartedTaskIsHandedToTheComputerAsTheTaskItself() =
        runTest {
            val session = FakeTask(id = RUN)
            val task = TrackedTask(RUN, session, commanded = true).also { it.ran(session.run) }
            slot.start = RunStart.Started(task)
            val handle = (tasks.run(request()) as TaskRunOutcome.Started).handle
            assertEquals(RUN, handle.id)
            assertSame(task.phase, handle.phase)
            session.append(TurnStarted(1))
            val log = handle.log()
            assertEquals(RUN, log.header.taskId)
            assertEquals("its records too", TurnStarted(1), log.records.lastOrNull()?.event)

            val cancel = async { handle.cancel() }
            runCurrent()
            assertEquals(listOf(StopCause.USER), session.run.stops)
            assertFalse("until its run stopped", cancel.isCompleted)
            session.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertTrue(cancel.isCompleted)
        }

    @Test
    fun theComputerFindsOnlyTheTaskTheSlotGivesUnderItsId() {
        assertNull("none followed", tasks.find(RUN))
        slot.tracked = TrackedTask(RUN, FakeTask(id = RUN), commanded = true)
        assertEquals(RUN, tasks.find(RUN)?.id)
        assertNull("another id", tasks.find(PC))
    }
}

private val RUN = TaskId("run-1")
private val PC = TaskId("pc-1")
