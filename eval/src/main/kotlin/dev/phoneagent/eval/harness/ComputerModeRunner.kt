package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.eval.device.ConfirmMode
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.oneLine
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.task.Task
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Mode A runs ([ComputerTasks]) in a batch. Before each run the phone's tool server is told how to
 * answer a call that needs its user: wait for them (an attended task) or refuse (an unattended one).
 * Each run is a new computer task, its log under [pcRoot]; once the run ended that log goes into the
 * run directory, with the phone's log of the task the calls ran in and the tool server's audit
 * lines of the run: those not in the log when it began that name that task or none. They are told
 * apart by content, not by offset, since the phone rewrites a full log with its last lines. While an
 * attended task runs, the batch's user ([BatchRuns.standIn]) answers what the phone's task of the
 * run asks its user, [pollMs] apart; until the phone's logs show which task that is, it answers
 * nothing.
 *
 * Each run calls the phone as [runClient] of its computer's task, which the phone names in the task
 * it opens: a run none of whose calls was answered (its first one waited until the run's time ran
 * out) finds its phone's task by that name, stops it with [phone] and keeps its log.
 *
 * The run does not count, and the batch stops, on a rate limit or a spent quota (the run tells of
 * it), when an exchange with the phone's tool server fails, when the log of the phone's task is not
 * found, or when the phone's task of an unanswered call is not, or the phone opened one the run did
 * not ask for. The phone lost while its logs are
 * pulled is a [RunLostException] naming the tasks the run had.
 */
internal class ComputerModeRunner(
    private val computer: ComputerTasks,
    private val server: ToolServer,
    private val runs: BatchRuns,
    private val pcRoot: Path,
    private val pollMs: Long,
    private val phone: PhoneTaskStop,
) : ModeRunner {
    private val pcStorage = FileStoragePort(pcRoot)
    private val time = TimeSource.Monotonic
    private val codec = SessionCodec()

    override suspend fun run(
        task: Task,
        dir: Path,
    ): RunOutcome {
        server.confirm(if (task.unattended) ConfirmMode.REFUSE else ConfirmMode.WAIT)
        val logs = runs.logs
        val before = logs.sessions()
        val auditBefore =
            logs
                .audit()
                ?.let(::auditLines)
                .orEmpty()
                .toSet()
        val sessionId = SessionId(UUID.randomUUID().toString())
        val files = SessionFiles(pcStorage, StoragePath(sessionId.value))
        val log = RunLog(TaskId(UUID.randomUUID().toString()), sessionId, files)
        var limit: ModelError? = null
        val opened = OpenedTask(logs, runClient(log.taskId).name, before)
        val started = time.markNow()
        val ran = ran(task, log, opened) { limit = it }
        val wallMs = started.elapsedNow().inWholeMilliseconds
        val pcFiles = pcLog(dir, sessionId)
        val pcTask = log.taskId.takeIf { pcFiles != null }
        val done = (ran as? Ran.Done)?.result?.takeIf { it.end !is ComputerEnd.PhoneFailed }
        val traced =
            keepingTasks(done?.phoneTask, pcTask) {
                if (done == null || done.phoneTask != null) {
                    Traced(done?.phoneTask, null)
                } else {
                    traced(opened, before, pcFiles?.get(SessionFiles.LOG_FILE))
                }
            }
        val phoneTask = traced.task ?: (ran as? Ran.Done)?.result?.phoneTask
        val session = keepingTasks(phoneTask, pcTask) { pulled(dir, phoneTask, before, auditBefore) }
        val invalid = invalid(ran, limit, traced, phoneTask, session != null)
        return RunOutcome(RunRecord(wallMs, invalid, phoneTask, pcTask, null), invalid?.detail)
    }

    /** The computer's log of [session], copied into the run directory [dir]; `null` when it wrote none. */
    private fun pcLog(
        dir: Path,
        session: SessionId,
    ): Map<String, ByteArray>? {
        val pcDir = pcRoot.resolve(session.value)
        if (!Files.isDirectory(pcDir, LinkOption.NOFOLLOW_LINKS)) return null
        return localFiles(pcDir).also { runs.writer.session(dir, PC_SESSION, it) }
    }

    /**
     * Pulls the log of [phoneTask] (made since [before]) into [dir], and the tool server's audit lines
     * of the run: those not in [auditBefore] that name [phoneTask] or none. The log, or `null` when it
     * is not found.
     */
    private fun pulled(
        dir: Path,
        phoneTask: TaskId?,
        before: Set<SessionId>,
        auditBefore: Set<String>,
    ): Map<String, ByteArray>? {
        val logs = runs.logs
        val pulled = phoneTask?.let { logs.session(it, before) }
        pulled?.let { runs.writer.session(dir, PHONE_SESSION, it) }
        logs.audit()?.let { audit ->
            val lines =
                auditLines(audit).filter {
                    it !in auditBefore &&
                        auditTaskOf(it) in setOf(null, phoneTask?.value)
                }
            runs.writer.audit(dir, lines.joinToString("") { "$it\n" }.encodeToByteArray())
        }
        return pulled
    }

    /** Why the run does not count, or `null`; [pulled] says whether the log of [phoneTask] was. */
    private fun invalid(
        ran: Ran,
        limit: ModelError?,
        traced: Traced,
        phoneTask: TaskId?,
        pulled: Boolean,
    ): HarnessInvalid? =
        when {
            ran is Ran.Failed -> {
                ran.reason
            }

            limit != null -> {
                HarnessInvalid(HarnessError.RATE_LIMITED, "the computer's request failed: ${limit.kind}")
            }

            (ran as Ran.Done).result.end is ComputerEnd.PhoneFailed -> {
                HarnessInvalid(HarnessError.DEVICE_LOST, "an exchange with the phone's tool server failed")
            }

            traced.untraced != null -> {
                HarnessInvalid(HarnessError.DEVICE_LOST, traced.untraced)
            }

            phoneTask != null && !pulled -> {
                HarnessInvalid(HarnessError.DEVICE_LOST, "the phone's log of its task ${phoneTask.value} was not found")
            }

            else -> {
                null
            }
        }

    /**
     * The phone's task of a run no call of which was answered: the one task [opened] finds once the
     * run ended ([OpenedTask.last], also one opened after the run's user found the first), the one
     * the phone opened for the run's calls, stopped with [phone]. Without it, why the run cannot
     * count when [pcLog] holds a call of a phone tool, which the phone may still run, when the phone
     * opened more than one task for the run's client (which is the run's cannot be told), or when it
     * opened a task since [before] for another.
     */
    private suspend fun traced(
        opened: OpenedTask,
        before: Set<SessionId>,
        pcLog: ByteArray?,
    ): Traced {
        val found = opened.last()
        if (found.size == 1) {
            phone.stop(found.single())
            return Traced(found.single(), null)
        }
        val untraced =
            when {
                found.size > 1 -> "the phone opened ${found.size} tasks for this run's client, so none is stopped"

                pcLog != null &&
                    calledPhone(
                        pcLog,
                    )
                -> "the phone's task of the computer's unanswered call was not found"

                (runs.logs.sessions() - before).isNotEmpty() -> "the phone opened a task this run did not ask for"

                else -> null
            }
        return Traced(null, untraced)
    }

    /** Whether the computer's log [bytes] holds a call of a phone tool; one core cannot read is taken to. */
    private fun calledPhone(bytes: ByteArray): Boolean =
        try {
            codec.read(bytes).records.any(::callsPhone)
        } catch (ignoredUnreadable: SessionLogException) {
            // The judge reports the log; it may hold a call the phone runs.
            true
        }

    /**
     * Runs [task] as the computer's task of [log], its user answering only prompts of the phone's task
     * [opened] finds; how it ended, or why it could not run.
     */
    private suspend fun ran(
        task: Task,
        log: RunLog,
        opened: OpenedTask,
        onLimit: (ModelError) -> Unit,
    ): Ran {
        val limits = task.limits
        val computerTask =
            ComputerTask(task.withWeb(runs.webPort), task.level, task.unattended, limits.steps, limits.timeoutS.seconds)
        val ours = TaskOwner { opened.owns(it) }
        return try {
            Ran.Done(
                coroutineScope {
                    val answering = if (task.unattended) null else launch { answer(runs.standIn(task), ours) }
                    try {
                        computer.run(computerTask, log, onLimit)
                    } finally {
                        answering?.cancel()
                    }
                },
            )
        } catch (lost: IOException) {
            // The phone's tool server stopped answering: the batch cannot go on.
            val detail = oneLine("the phone's tool server failed: ${lost.message}")
            Ran.Failed(HarnessInvalid(HarnessError.DEVICE_LOST, detail))
        }
    }

    /** Answers the phone's prompts of the tasks [ours] owns until cancelled, each once. */
    private suspend fun answer(
        answerer: PromptAnswerer,
        ours: TaskOwner,
    ) {
        val answered = mutableSetOf<PromptId>()
        while (true) {
            answerer.answer(answered, ours)
            delay(pollMs)
        }
    }

    /** How a computer task ran: to its end, or not at all for [Failed.reason]. */
    private sealed interface Ran {
        data class Done(
            val result: ComputerRunResult,
        ) : Ran

        data class Failed(
            val reason: HarnessInvalid,
        ) : Ran
    }
}

/**
 * The phone's task opened since [before] for [client], the name the run's calls give ([runClient]),
 * as the phone's [logs] show it ([PhoneLogs.openedFor]): found once and then kept while the run's
 * user answers, so it answers the prompts of the same task. Until the logs show one, no task is the
 * run's, so a prompt is only read, not answered: a prompt id alone could be another task's. When
 * they show more than one, none is the run's. Once the run ended the logs are read again ([last]):
 * a task opened for the client after the first was found makes none the run's from then on.
 */
private class OpenedTask(
    private val logs: PhoneLogs,
    private val client: String,
    private val before: Set<SessionId>,
) {
    @Volatile
    private var kept: List<TaskId> = emptyList()

    /** The tasks the phone opened for the client; none while its logs show none. */
    fun found(): List<TaskId> {
        if (kept.isEmpty()) kept = logs.openedFor(client, before)
        return kept
    }

    /**
     * The tasks the phone opened for the client as its logs show them now, with those found before
     * (a task once found stays one); kept, so [owns] goes by them from then on.
     */
    fun last(): List<TaskId> = (kept + logs.openedFor(client, before)).distinct().also { kept = it }

    /** Whether [task] is the one task the phone opened for the client. */
    fun owns(task: TaskId): Boolean = found().singleOrNull() == task
}

/** The phone's [task] a run traced, or why it could not ([untraced]); neither when it made none. */
private class Traced(
    val task: TaskId?,
    val untraced: String?,
)

/**
 * The whole lines of the tool server's audit log [bytes]; a last line without its line break is
 * being written and is left for the next read.
 */
private fun auditLines(bytes: ByteArray): List<String> = bytes.decodeToString().split('\n').dropLast(1)

/**
 * The phone task [line] of the audit log names (`taskId`), or `null` when it names none or cannot be
 * read: such a line is kept with the run, which may be its.
 */
private fun auditTaskOf(line: String): String? {
    val json =
        try {
            Json.parseToJsonElement(line)
        } catch (ignoredUnreadable: SerializationException) {
            // A line core did not write whole names no task.
            return null
        }
    return ((json as? JsonObject)?.get(AUDIT_TASK) as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** The regular files under [dir], by their path in it with `/`; a link is not followed and not read. */
private fun localFiles(dir: Path): Map<String, ByteArray> =
    Files.walk(dir).use { paths ->
        paths
            .filter { it.isRegularFile(LinkOption.NOFOLLOW_LINKS) }
            .toList()
            .associate { file -> file.relativeTo(dir).joinToString("/") to file.readBytes() }
    }

/** Key of the phone task in a line of the tool server's audit log. */
private const val AUDIT_TASK = "taskId"

/** Runs computer tasks of mode A: [ComputerRun] in a batch, a script in tests. */
internal fun interface ComputerTasks {
    /** Runs [task] as the computer's task of [log], telling [onLimit] of a rate limit or a spent quota. */
    suspend fun run(
        task: ComputerTask,
        log: RunLog,
        onLimit: (ModelError) -> Unit,
    ): ComputerRunResult
}
