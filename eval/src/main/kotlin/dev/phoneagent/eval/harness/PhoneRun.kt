package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.mcp.TASK_WAIT_MS
import dev.phoneagent.eval.mcp.TaskTools
import dev.phoneagent.eval.mcp.ended
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Why the harness cancelled a mode B task before it ended by itself; the run's record keeps it
 * (`harnessStop` in `run.json`), since the phone's log only says the task was stopped.
 */
@Serializable
internal enum class HarnessStop {
    /** The task took more steps than its limit. */
    @SerialName("steps")
    STEPS,

    /** The task ran out of its wall time. */
    @SerialName("wall-clock")
    WALL_CLOCK,

    /** The task used up the model requests the batch had left when it started. */
    @SerialName("requests")
    REQUESTS,

    /** The task waited for the phone to be unlocked, which the stand-in cannot do. */
    @SerialName("unlock")
    UNLOCK,
}

/**
 * A mode B run: the phone's task, its report once it no longer ran, and why the harness cancelled
 * it ([stop]), `null` when it ended by itself.
 */
internal data class PhoneRunResult(
    val stop: HarnessStop?,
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
 * starts it (`task_run`, capped at the task's steps), then waits on it (`task_wait`) [waitMs] at a
 * time, or what is left of its wall time when that is less, but never less than the phone's shortest
 * wait ([TASK_WAIT_MS]): with under that left, the last wait may end that much past the task's time,
 * and the task is cancelled as out of time unless it ended. While it waits for the user, the [user]
 * answers the prompt it shows, each prompt once, and only a prompt of the task `task_run` gave; an
 * unattended task has none to answer. Between
 * waits [run] cancels the task when it went past its steps, used all the requests it had, or ran
 * out of its time, so it may take up to one wait more steps (the judge counts the steps from the
 * log) and send the requests of one wait more, and when it waits for the phone to be unlocked,
 * which nobody does. Once the task no longer runs, `task_status` gives its last report; whether it
 * sent more requests than it had is for the caller to check on that report. Once started, the phone lost is a
 * [RunLostException] naming the task, which is cancelled first as far as the phone still answers.
 */
internal class PhoneRun(
    private val tools: TaskTools,
    private val user: PromptAnswerer,
    private val waitMs: Long,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(waitMs in TASK_WAIT_MS) { "the phone waits $TASK_WAIT_MS ms, not $waitMs" }
    }

    /**
     * Runs [task] on the phone; [seen] keeps the most requests any report of it gave (start, wait,
     * cancel, status), also when the run throws.
     */
    suspend fun run(
        task: PhoneTask,
        seen: SeenRequests = SeenRequests(),
    ): PhoneRunResult {
        val started = seen.of(tools.run(task.prompt, task.unattended, task.steps))
        val id = started.taskId
        return keepingTasks(id, null, onLost = { lost -> cancelAfter(id, lost, seen) }) {
            followed(task, started, seen)
        }
    }

    /** Follows the task [started] reports on until it no longer runs. */
    private suspend fun followed(
        task: PhoneTask,
        started: TaskReport,
        seen: SeenRequests,
    ): PhoneRunResult {
        val id = started.taskId
        val clock = time.markNow()
        val answered = mutableSetOf<PromptId>()
        var report = started
        var stop: HarnessStop? = null
        while (!report.ended) {
            stop = over(task, report, clock.elapsedNow())
            if (stop != null) {
                seen.of(tools.cancel(id))
                break
            }
            if (report.state == TaskReport.State.WAITING_FOR_USER && !task.unattended) {
                user.answer(answered) { it == id }
            }
            val left = (task.timeout - clock.elapsedNow()).inWholeMilliseconds
            report = seen.of(tools.await(id, left.coerceIn(TASK_WAIT_MS.first, waitMs)))
        }
        return PhoneRunResult(stop, id, seen.of(tools.status(id)))
    }

    /** Cancels [id] once [lost] stopped following it, as far as the phone still answers; a failure joins [lost]. */
    private suspend fun cancelAfter(
        id: TaskId,
        lost: Exception,
        seen: SeenRequests,
    ) {
        try {
            seen.of(tools.cancel(id))
        } catch (failed: IOException) {
            // The tool server is gone too: the batch stops and the teardown turns it off.
            lost.addSuppressed(failed)
        }
    }

    /**
     * Why [report]'s task is cancelled after [elapsed]: it waits to be unlocked, is past its steps,
     * has no request left (its next one would be past the batch's budget), or is out of time.
     */
    private fun over(
        task: PhoneTask,
        report: TaskReport,
        elapsed: Duration,
    ): HarnessStop? =
        when {
            report.waitingFor == TaskReport.Waiting.UNLOCK -> HarnessStop.UNLOCK
            report.steps > task.steps -> HarnessStop.STEPS
            report.requests >= task.requests -> HarnessStop.REQUESTS
            elapsed >= task.timeout -> HarnessStop.WALL_CLOCK
            else -> null
        }
}

/** The most model requests the reports of one phone task said it had sent, 0 before any. */
internal class SeenRequests {
    /** The most requests a report gave so far. */
    var most: Int = 0
        private set

    /** [report], once its requests are counted. */
    fun of(report: TaskReport): TaskReport {
        most = maxOf(most, report.requests)
        return report
    }
}

/**
 * Answers the prompt the phone's task waits on, unless it is in [answered] or its task is not the
 * run's ([TaskOwner]); adds what it answered.
 */
internal fun interface PromptAnswerer {
    /** Answers the pending prompt once, if [ours] owns its task. */
    suspend fun answer(
        answered: MutableSet<PromptId>,
        ours: TaskOwner,
    )
}

/** Whether a phone task is the run's own, the only one whose prompts the run's user answers. */
internal fun interface TaskOwner {
    /** Whether [task] is the run's. */
    suspend fun owns(task: TaskId): Boolean
}

/**
 * [StandIn] answering through [prompts]: the pending prompt, when its task is the run's and it has not
 * answered it, naming the task in the answer, so the phone takes it only while that task is current.
 * [beforeCard] runs once, before the first card is answered.
 */
internal fun StandIn.answerer(
    prompts: PhonePrompts,
    beforeCard: suspend () -> Unit = {},
): PromptAnswerer {
    var carded = false
    return PromptAnswerer { answered, ours ->
        val prompt = prompts.pending()
        if (prompt != null && ours.owns(prompt.task) && answered.add(prompt.id)) {
            if (prompt is PendingPrompt.Confirm && !carded) {
                carded = true
                beforeCard()
            }
            prompts.answer(prompt.task, prompt.id, reply(prompt))
        }
    }
}
