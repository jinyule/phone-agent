package dev.phoneagent.eval.harness

import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.eval.mcp.TaskTools
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.remote.STOPPING
import dev.phoneagent.eval.task.Task
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Mode B runs ([PhoneRun]) in a batch: each task may send at most the requests the batch's budget
 * ([BatchRuns.budget]) has left (the batch starts a run only while one is), and spends what its
 * report says it sent. Its log is pulled into the run directory.
 *
 * The run does not count, and the batch stops, when the task sent more requests than were left
 * (the harness cancelled it), when it waited for the phone to be unlocked (cancelled too: the
 * device was not ready), when its log shows an attempt that failed on a rate limit or a spent
 * quota, or when the harness cannot find its log. A retry in the log stops the batch too, since
 * the phone must not retry in a batch; the run itself still counts. The phone lost once the task
 * started is a [RunLostException] naming it.
 *
 * @param waitMs how long one `task_wait` waits.
 */
internal class PhoneModeRunner(
    private val tools: TaskTools,
    private val runs: BatchRuns,
    private val waitMs: Long,
    private val time: TimeSource = TimeSource.Monotonic,
    private val codec: SessionCodec = SessionCodec(),
) : ModeRunner {
    override suspend fun run(
        task: Task,
        dir: Path,
    ): RunOutcome {
        val before = runs.logs.sessions()
        val started = time.markNow()
        val limits = task.limits
        val timeout = limits.timeoutS.seconds
        val phoneTask = PhoneTask(task.withWeb(runs.webPort), task.unattended, limits.steps, timeout, runs.budget.left)
        val result = PhoneRun(tools, runs.standIn(task), waitMs, time).run(phoneTask)
        val wallMs = started.elapsedNow().inWholeMilliseconds
        runs.budget.spend(result.report.requests)
        val id = result.taskId
        val session = keepingTasks(id, null) { runs.logs.session(id, before) }
        if (session == null) {
            val lost = HarnessInvalid(HarnessError.DEVICE_LOST, "the phone's log of its task ${id.value} was not found")
            return RunOutcome(RunRecord(wallMs, lost, id, null), lost.detail)
        }
        runs.writer.session(dir, PHONE_SESSION, session)
        val events = session[SessionFiles.LOG_FILE]?.let(::eventsOf).orEmpty()
        val over =
            "the phone's task sent ${result.report.requests} requests, more than the batch's ${phoneTask.requests} left"
                .takeIf { result.end == PhoneEnd.OVER_BUDGET }
        val limit = over ?: events.firstNotNullOfOrNull(::limitOf)
        val retry = events.filterIsInstance<RequestRetry>().firstOrNull()
        val invalid =
            if (result.end == PhoneEnd.LOCKED) {
                HarnessInvalid(HarnessError.DEVICE_NOT_READY, "the phone's task waited for the phone to be unlocked")
            } else {
                limit?.let { HarnessInvalid(HarnessError.RATE_LIMITED, it) }
            }
        val stop =
            invalid?.detail ?: retry?.let {
                "the phone's task retried a request after ${it.error}, which a batch must not"
            }
        return RunOutcome(RunRecord(wallMs, invalid, id, null), stop)
    }

    /** The events of the log [bytes]; none when core cannot read it, which the judge reports. */
    private fun eventsOf(bytes: ByteArray): List<SessionEvent> =
        try {
            codec.read(bytes).records.map { it.event }
        } catch (ignoredUnreadable: SessionLogException) {
            // The judge reads the log again and reports it; nothing in it says the batch must stop.
            emptyList()
        }
}

/** Why [event] stops the batch: an attempt that failed on a rate limit or a spent quota; else `null`. */
private fun limitOf(event: SessionEvent): String? =
    (event as? AssistantAttempt)
        ?.takeIf { it.error in STOPPING }
        ?.let { "the phone's task failed a request: ${it.error}" }
