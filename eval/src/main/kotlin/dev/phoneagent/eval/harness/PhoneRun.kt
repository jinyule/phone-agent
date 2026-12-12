package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.mcp.TaskTools
import dev.phoneagent.eval.mcp.ended
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.TimeSource

/** How a mode B run ended. */
internal enum class PhoneEnd {
    /** The phone's task ended by itself: done, idle or stopped. */
    ENDED,

    /** The task took more steps than its limit; the harness cancelled it. */
    LIMIT,

    /** The task ran out of its time; the harness cancelled it. */
    TIMED_OUT,

    /** The task sent more model requests than the batch had left; the harness cancelled it. */
    OVER_BUDGET,

    /** The task waited for the phone to be unlocked, which the stand-in cannot do; the harness cancelled it. */
    LOCKED,
}

/** A mode B run: how it ended, the phone's task, and its report once it no longer ran. */
internal data class PhoneRunResult(
    val end: PhoneEnd,
    val taskId: TaskId,
    val report: TaskReport,
)

/**
 * What the phone runs in mode B: the user's [prompt] (its pages already on the fake server),
 * [unattended] or not, with at most [steps] steps, [timeout] of wall time and [requests] model
 * requests, the most the batch has left.
 */
internal data class PhoneTask(
    val prompt: String,
    val unattended: Boolean,
    val steps: Int,
    val timeout: Duration,
    val requests: Int,
) {
    init {
        require(requests > 0) { "a task needs a request left in the batch, has $requests" }
    }
}

/**
 * Mode B: the phone runs the task with its own main model, through its task-level [tools]. [run]
 * starts it (`task_run`, capped at the task's steps), then waits on it [waitMs] at a time
 * (`task_wait`). While it waits for the user, the [user] answers the prompt it shows, each prompt
 * once; an unattended task has none to answer. Between waits [run] cancels the task when it went
 * past its steps, its requests or its time, so it may run up to one wait longer (the judge counts
 * the steps from the log), and when it waits for the phone to be unlocked, which nobody does. Once
 * the task no longer runs, `task_status` gives its last report. Once started, the phone lost is a
 * [RunLostException] naming the task, which is cancelled first as far as the phone still answers.
 */
internal class PhoneRun(
    private val tools: TaskTools,
    private val user: PromptAnswerer,
    private val waitMs: Long,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    /** Runs [task] on the phone. */
    suspend fun run(task: PhoneTask): PhoneRunResult {
        val started = tools.run(task.prompt, task.unattended, task.steps)
        val id = started.taskId
        return keepingTasks(id, null, onLost = { lost -> cancelAfter(id, lost) }) { followed(task, started) }
    }

    /** Follows the task [started] reports on until it no longer runs. */
    private suspend fun followed(
        task: PhoneTask,
        started: TaskReport,
    ): PhoneRunResult {
        val id = started.taskId
        val clock = time.markNow()
        val answered = mutableSetOf<PromptId>()
        var report = started
        var end: PhoneEnd? = null
        while (!report.ended) {
            end = over(task, report, clock.elapsedNow())
            if (end != null) {
                tools.cancel(id)
                break
            }
            if (report.state == TaskReport.State.WAITING_FOR_USER && !task.unattended) user.answer(answered)
            report = tools.await(id, waitMs)
        }
        return PhoneRunResult(end ?: PhoneEnd.ENDED, id, tools.status(id))
    }

    /** Cancels [id] once [lost] stopped following it, as far as the phone still answers; a failure joins [lost]. */
    private suspend fun cancelAfter(
        id: TaskId,
        lost: Exception,
    ) {
        try {
            tools.cancel(id)
        } catch (failed: IOException) {
            // The tool server is gone too: the batch stops and the teardown turns it off.
            lost.addSuppressed(failed)
        }
    }

    /** Why [report]'s task is cancelled after [elapsed]: it waits to be unlocked or is past a limit. */
    private fun over(
        task: PhoneTask,
        report: TaskReport,
        elapsed: Duration,
    ): PhoneEnd? =
        when {
            report.waitingFor == TaskReport.Waiting.UNLOCK -> PhoneEnd.LOCKED
            report.steps > task.steps -> PhoneEnd.LIMIT
            report.requests > task.requests -> PhoneEnd.OVER_BUDGET
            elapsed >= task.timeout -> PhoneEnd.TIMED_OUT
            else -> null
        }
}

/** Answers the prompt the phone's task waits on, unless it is in [answered]; adds what it answered. */
internal fun interface PromptAnswerer {
    /** Answers the pending prompt once. */
    suspend fun answer(answered: MutableSet<PromptId>)
}

/** [StandIn] answering through [prompts]: the pending prompt, when there is one it has not answered. */
internal fun StandIn.answerer(prompts: PhonePrompts): PromptAnswerer =
    PromptAnswerer { answered ->
        val prompt = prompts.pending()
        if (prompt != null && answered.add(prompt.id)) prompts.answer(prompt.id, reply(prompt))
    }
