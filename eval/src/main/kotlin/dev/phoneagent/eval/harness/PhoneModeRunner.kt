package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.eval.device.deviceFailure
import dev.phoneagent.eval.mcp.TaskTools
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.remote.STOPPING
import dev.phoneagent.eval.task.Task
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Mode B runs ([PhoneRun]) in a batch: each task may send at most the requests the batch's budget
 * ([BatchRuns.budget]) has left when it starts (the batch starts a run only while one is), and spends
 * what it sent: the most of what any of its reports (start, wait, cancel, status) and its log say.
 * When the phone is lost before the log is read, or the harness finds no log core can read, the
 * budget spends what the reports said and marks the rest unknown ([RequestBudget.uncounted]). Its
 * log is pulled into the run directory. Why the harness cancelled the task, if it did, goes into the
 * run's record.
 *
 * The run does not count, and the batch stops, when the task sent more requests than it had, or
 * used all it had while still running (the harness cancelled it: its next request would have been
 * past the budget), when it waited for the phone to be unlocked (cancelled too: the device was not
 * ready), when its log shows an attempt that failed on a rate limit or a spent quota, when its last
 * report's end or answer is not what its log says (the log is what the judge reads), or when the
 * harness cannot find its log. A retry in the log stops the batch too, since the phone must not
 * retry in a batch; the run itself still counts. The phone lost once the task started is a
 * [RunLostException] naming it.
 *
 * A log core can read also gets its `live.json` from [imports], for a replay fixture made of it; one
 * that cannot be made is logged, and the run counts all the same.
 *
 * @param waitMs how long one `task_wait` waits at most.
 * @param imports `null` for a checkout with changes, whose commit does not say what the phone ran.
 */
internal class PhoneModeRunner(
    private val tools: TaskTools,
    private val runs: BatchRuns,
    private val waitMs: Long,
    private val imports: ImportManifests?,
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
        val seen = SeenRequests()
        val result = counting(seen) { PhoneRun(tools, runs.standIn(task), waitMs, time).run(phoneTask, seen) }
        val wallMs = started.elapsedNow().inWholeMilliseconds
        val id = result.taskId
        // In the log before anything can fail: a log that cannot be pulled leaves no other count.
        runs.writer.log("the phone reported ${seen.most} requests of its task ${id.value}")
        val session = counting(seen) { keepingTasks(id, null) { runs.logs.session(id, before) } }
        val log = session?.get(SessionFiles.LOG_FILE)?.let(::logOf)
        val logged = log?.let { TaskReport.of(it, Phase.Done) }
        val sent = maxOf(seen.most, logged?.requests ?: 0)
        if (logged == null) runs.budget.uncounted(sent) else runs.budget.spend(sent)
        if (session == null) {
            val lost = HarnessInvalid(HarnessError.DEVICE_LOST, "the phone's log of its task ${id.value} was not found")
            return RunOutcome(RunRecord(wallMs, lost, id, null, result.stop), lost.detail)
        }
        runs.writer.session(dir, PHONE_SESSION, session + importOf(task, log))
        val events = log?.records.orEmpty().map { it.event }
        val invalid =
            overOrLocked(result, phoneTask.requests, sent) ?: limitOf(events) ?: differs(result.report, logged)
        val retry = events.filterIsInstance<RequestRetry>().firstOrNull()
        val stop =
            invalid?.detail ?: retry?.let {
                "the phone's task retried a request after ${it.error}, which a batch must not"
            }
        return RunOutcome(RunRecord(wallMs, invalid, id, null, result.stop), stop)
    }

    /** The [IMPORT_MANIFEST] of the run of [task] whose phone log is [log], or no file. */
    private fun importOf(
        task: Task,
        log: SessionLog?,
    ): Map<String, ByteArray> {
        if (imports == null || log == null) return emptyMap()
        var manifest: String? = null
        deviceFailure { manifest = imports.of(task, log) }?.let {
            runs.writer.log("$IMPORT_MANIFEST of ${task.id} was not written: $it")
        }
        return listOfNotNull(manifest).associate { IMPORT_MANIFEST to it.encodeToByteArray() }
    }

    /**
     * What [block] gives; when it loses the phone (also before `task_run` answered, when the task may
     * have started), the budget spends the requests [seen] knows the task sent, the rest unknown, and
     * the loss goes on.
     */
    private inline fun <T> counting(
        seen: SeenRequests,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (lost: RunLostException) {
            // The phone may have sent more than its last report said; the manifest tells.
            runs.budget.uncounted(seen.most)
            throw lost
        } catch (lost: IOException) {
            // task_run got no answer: the task may run, and send, all the same.
            runs.budget.uncounted(seen.most)
            throw lost
        }

    /** The log [bytes]; `null` when core cannot read it, which the judge reports. */
    private fun logOf(bytes: ByteArray): SessionLog? =
        try {
            codec.read(bytes)
        } catch (ignoredUnreadable: SessionLogException) {
            // The judge reads the log again and reports it; nothing in it says the batch must stop.
            null
        }
}

/**
 * Why the run of [result] does not count by how it ended and what it [sent] of the [left] requests it
 * had: it waited to be unlocked, sent more, or used them all while it still ran; `null` when none.
 */
private fun overOrLocked(
    result: PhoneRunResult,
    left: Int,
    sent: Int,
): HarnessInvalid? =
    when {
        result.stop == HarnessStop.UNLOCK -> {
            HarnessInvalid(HarnessError.DEVICE_NOT_READY, "the phone's task waited for the phone to be unlocked")
        }

        sent > left -> {
            HarnessInvalid(
                HarnessError.RATE_LIMITED,
                "the phone's task sent $sent requests, more than the batch's $left left",
            )
        }

        result.stop == HarnessStop.REQUESTS -> {
            HarnessInvalid(
                HarnessError.RATE_LIMITED,
                "the phone's task used the batch's $left requests left and was cancelled",
            )
        }

        else -> {
            null
        }
    }

/**
 * Why the run does not count when its last [report] ended otherwise, or with another answer, than
 * [logged], the report its log gives (`null`: no log core can read): the judge reads the log.
 */
private fun differs(
    report: TaskReport,
    logged: TaskReport?,
): HarnessInvalid? =
    HarnessInvalid(HarnessError.REPORT_DIFFERS, "the phone's report of how its task ended differs from its log")
        .takeIf { logged != null && (logged.turnEnd != report.turnEnd || logged.answer != report.answer) }

/** Why [events] stop the batch: an attempt that failed on a rate limit or a spent quota; else `null`. */
private fun limitOf(events: List<SessionEvent>): HarnessInvalid? =
    events
        .filterIsInstance<AssistantAttempt>()
        .firstOrNull { it.error in STOPPING }
        ?.let { HarnessInvalid(HarnessError.RATE_LIMITED, "the phone's task failed a request: ${it.error}") }
