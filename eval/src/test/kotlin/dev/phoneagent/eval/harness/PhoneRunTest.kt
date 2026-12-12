package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Mode B: the phone runs the task; the harness waits, answers as the user, and cancels past a limit. */
class PhoneRunTest {
    private val tools = FakeTaskTools()
    private val time = TestTimeSource()
    private val answers = mutableListOf<Int>()

    /** For each answer, whether the run's task and another one are the run's. */
    private val owned = mutableListOf<Pair<Boolean, Boolean>>()
    private val runner =
        PhoneRun(
            tools,
            { _, ours ->
                answers += tools.calls.size
                owned += ours.owns(TASK) to ours.owns(TaskId("another-task"))
            },
            WAIT_MS,
            time,
        )
    private val task = PhoneTask("打开设置", unattended = false, steps = 5, timeout = 2.minutes, requests = 10)

    @Test
    fun `a task that ends by itself is waited on, its prompts answered, and read once more`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.WAITING_FOR_USER, steps = 2, waiting = TaskReport.Waiting.CONFIRM))
            tools.next(report(TaskReport.State.DONE, steps = 3))
            tools.next(report(TaskReport.State.DONE, steps = 3))
            val result = runner.run(task)
            assertEquals(PhoneRunResult(null, TASK, report(TaskReport.State.DONE, steps = 3)), result)
            assertEquals(listOf("run 打开设置 false 5", AWAIT, AWAIT, STATUS), tools.calls)
            assertEquals(listOf(2), answers, "answered once, after the wait that found it waiting")
            assertEquals(listOf(true to false), owned, "only the task task_run gave is the run's")
        }

    @Test
    fun `an unattended task is never answered`() =
        runTest {
            tools.next(report(TaskReport.State.WAITING_FOR_USER, steps = 1, waiting = TaskReport.Waiting.QUESTION))
            tools.next(report(TaskReport.State.IDLE, steps = 1))
            tools.next(report(TaskReport.State.IDLE, steps = 1))
            runner.run(task.copy(unattended = true))
            assertEquals(emptyList<Int>(), answers)
            assertEquals("run 打开设置 true 5", tools.calls.first())
        }

    @Test
    fun `a task waiting for the phone to be unlocked is cancelled, and nobody tries to answer`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.WAITING_FOR_USER, steps = 1, waiting = TaskReport.Waiting.UNLOCK))
            tools.next(stopped(steps = 1))
            tools.next(stopped(steps = 1))
            assertEquals(HarnessStop.UNLOCK, runner.run(task).stop)
            assertEquals(listOf("run 打开设置 false 5", AWAIT, CANCEL, STATUS), tools.calls)
            assertEquals(emptyList<Int>(), answers)
        }

    @Test
    fun `a task past its steps is cancelled as a limit`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 5))
            tools.next(report(TaskReport.State.RUNNING, steps = 6))
            tools.next(stopped(steps = 6))
            tools.next(stopped(steps = 6))
            val result = runner.run(task)
            assertEquals(HarnessStop.STEPS, result.stop)
            assertEquals(listOf("run 打开设置 false 5", AWAIT, CANCEL, STATUS), tools.calls)
        }

    @Test
    fun `a task that used all the requests it had is cancelled, one short of them it is not`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1, requests = 9))
            tools.next(report(TaskReport.State.RUNNING, steps = 2, requests = 10))
            tools.next(stopped(steps = 2))
            tools.next(stopped(steps = 2))
            assertEquals(HarnessStop.REQUESTS, runner.run(task).stop)
            assertEquals(listOf("run 打开设置 false 5", AWAIT, CANCEL, STATUS), tools.calls)
        }

    @Test
    fun `a task past its time is cancelled as timed out`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.onAwait = { time += 1.minutes }
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(stopped(steps = 1))
            tools.next(stopped(steps = 1))
            assertEquals(HarnessStop.WALL_CLOCK, runner.run(task).stop)
            assertEquals(
                listOf("run 打开设置 false 5", AWAIT, AWAIT, CANCEL, STATUS),
                tools.calls,
            )
        }

    @Test
    fun `a wait is no longer than the task's wall time left`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.onAwait = { time += 118.seconds }
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.DONE, steps = 1))
            tools.next(report(TaskReport.State.DONE, steps = 1))
            assertEquals(null, runner.run(task).stop)
            assertEquals(listOf("run 打开设置 false 5", AWAIT, "await $TASK_ID 2000", STATUS), tools.calls)
        }

    @Test
    fun `with under a second of its time left, the last wait is the phone's shortest, then the task is cancelled`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.onAwait = { time += 119_700.milliseconds }
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(stopped(steps = 1))
            tools.next(stopped(steps = 1))
            assertEquals(HarnessStop.WALL_CLOCK, waitedOnly().stop)
            assertEquals(
                listOf("run 打开设置 false 5", AWAIT, "await $TASK_ID 1000", CANCEL, STATUS),
                tools.calls,
                "300 ms left: the wait is the 1000 ms the phone takes at least, not 300",
            )
        }

    @Test
    fun `a task that ends in its last short wait ended by itself`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.onAwait = { time += 119_700.milliseconds }
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.DONE, steps = 1))
            tools.next(report(TaskReport.State.DONE, steps = 1))
            assertEquals(null, waitedOnly().stop)
            assertEquals(listOf("run 打开设置 false 5", AWAIT, "await $TASK_ID 1000", STATUS), tools.calls)
        }

    @Test
    fun `a run waits as long as the phone takes, no shorter and no longer`() {
        for (waitMs in listOf(999L, 60_001L)) {
            assertThrows<IllegalArgumentException> { PhoneRun(tools, { _, _ -> }, waitMs, time) }
        }
    }

    @Test
    fun `a task needs a request left`() {
        assertThrows<IllegalArgumentException> { task.copy(requests = 0) }
    }

    /**
     * [runner]'s run of [task], the cell failing (not erroring) when the run asks the phone for a
     * wait it refuses, as [FakeTaskTools.await] does.
     */
    private suspend fun waitedOnly() =
        try {
            runner.run(task)
        } catch (refused: IllegalArgumentException) {
            // A wait outside what the phone takes: the batch would have ended here, so the cell fails.
            fail("the run asked the phone for a wait it refuses: ${refused.message}")
        }

    private fun report(
        state: TaskReport.State,
        steps: Int,
        requests: Int = steps,
        waiting: TaskReport.Waiting? = null,
    ) = TaskReport(TASK, state, waiting, null, null, null, steps, requests, START, START, null)

    private fun stopped(steps: Int) =
        TaskReport(
            TASK,
            TaskReport.State.STOPPED,
            null,
            TaskReport.Stop.USER,
            null,
            null,
            steps,
            steps,
            START,
            START,
            null,
        )

    private companion object {
        val TASK = TaskId(TASK_ID)
        const val TASK_ID = "phone-task-1"
        const val CANCEL = "cancel $TASK_ID"
        const val STATUS = "status $TASK_ID"
        const val WAIT_MS = 5_000L
        const val AWAIT = "await $TASK_ID $WAIT_MS"
        const val START = 1_000L
    }
}
