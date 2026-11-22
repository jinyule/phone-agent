package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.mcp.TaskTools
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Mode B: the phone runs the task; the harness waits, answers as the user, and cancels past a limit. */
class PhoneRunTest {
    private val tools = FakeTaskTools()
    private val time = TestTimeSource()
    private val answers = mutableListOf<Int>()
    private val runner = PhoneRun(tools, { answers += tools.calls.size }, WAIT_MS, time)
    private val task = PhoneTask("打开设置", unattended = false, steps = 5, timeout = 2.minutes, requests = 10)

    @Test
    fun `a task that ends by itself is waited on, its prompts answered, and read once more`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1))
            tools.next(report(TaskReport.State.WAITING_FOR_USER, steps = 2, waiting = TaskReport.Waiting.CONFIRM))
            tools.next(report(TaskReport.State.DONE, steps = 3))
            tools.next(report(TaskReport.State.DONE, steps = 3))
            val result = runner.run(task)
            assertEquals(PhoneRunResult(PhoneEnd.ENDED, TASK, report(TaskReport.State.DONE, steps = 3)), result)
            assertEquals(listOf("run 打开设置 false 5", "await $WAIT_MS", "await $WAIT_MS", "status"), tools.calls)
            assertEquals(listOf(2), answers, "answered once, after the wait that found it waiting")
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
    fun `a task past its steps is cancelled as a limit`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 5))
            tools.next(report(TaskReport.State.RUNNING, steps = 6))
            tools.next(stopped(steps = 6))
            tools.next(stopped(steps = 6))
            val result = runner.run(task)
            assertEquals(PhoneEnd.LIMIT, result.end)
            assertEquals(listOf("run 打开设置 false 5", "await $WAIT_MS", "cancel", "status"), tools.calls)
        }

    @Test
    fun `a task past the batch's requests is cancelled as over the budget`() =
        runTest {
            tools.next(report(TaskReport.State.RUNNING, steps = 1, requests = 10))
            tools.next(report(TaskReport.State.RUNNING, steps = 2, requests = 11))
            tools.next(stopped(steps = 2))
            tools.next(stopped(steps = 2))
            assertEquals(PhoneEnd.OVER_BUDGET, runner.run(task).end)
            assertEquals(listOf("run 打开设置 false 5", "await $WAIT_MS", "cancel", "status"), tools.calls)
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
            assertEquals(PhoneEnd.TIMED_OUT, runner.run(task).end)
            assertEquals(
                listOf("run 打开设置 false 5", "await $WAIT_MS", "await $WAIT_MS", "cancel", "status"),
                tools.calls,
            )
        }

    @Test
    fun `a task needs a request left`() {
        assertThrows<IllegalArgumentException> { task.copy(requests = 0) }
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

    /** Answers from a script: [next] queues the reports, in the order the calls ask for them. */
    private class FakeTaskTools : TaskTools {
        private val reports = ArrayDeque<TaskReport>()
        val calls = mutableListOf<String>()
        var onAwait: () -> Unit = {}

        fun next(report: TaskReport) {
            reports.addLast(report)
        }

        private fun answer(call: String): TaskReport {
            calls += call
            return reports.removeFirst()
        }

        override suspend fun run(
            prompt: String,
            unattended: Boolean,
            maxSteps: Int?,
        ): TaskReport = answer("run $prompt $unattended $maxSteps")

        override suspend fun status(taskId: TaskId): TaskReport = answer("status")

        override suspend fun await(
            taskId: TaskId,
            timeoutMs: Long,
        ): TaskReport {
            onAwait()
            return answer("await $timeoutMs")
        }

        override suspend fun cancel(taskId: TaskId): TaskReport = answer("cancel")
    }

    private companion object {
        val TASK = TaskId("phone-task-1")
        const val WAIT_MS = 5_000L
        const val START = 1_000L
    }
}
