package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.eval.device.ConfirmMode
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.oneLine
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.remote.BuildMismatchException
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
 * attended task runs, the batch's user ([BatchRuns.standIn])
 * answers what the phone asks its user, [pollMs] apart.
 *
 * The run does not count, and the batch stops, on a rate limit or a spent quota (the run tells of
 * it), when the phone is not this checkout's build, when an exchange with the phone's tool server
 * fails, or when the log of the phone's task is not found. The phone lost while its logs are pulled
 * is a [RunLostException] naming the tasks the run had.
 */
internal class ComputerModeRunner(
    private val computer: ComputerTasks,
    private val server: ToolServer,
    private val runs: BatchRuns,
    private val pcRoot: Path,
    private val pollMs: Long,
    private val time: TimeSource = TimeSource.Monotonic,
) : ModeRunner {
    private val pcStorage = FileStoragePort(pcRoot)

    override suspend fun run(
        task: Task,
        dir: Path,
    ): RunOutcome {
        server.confirm(if (task.unattended) ConfirmMode.REFUSE else ConfirmMode.WAIT)
        val logs = runs.logs
        val writer = runs.writer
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
        val started = time.markNow()
        val ran = ran(task, log) { limit = it }
        val wallMs = started.elapsedNow().inWholeMilliseconds
        val pcDir = pcRoot.resolve(sessionId.value)
        val pcLogged = Files.isDirectory(pcDir, LinkOption.NOFOLLOW_LINKS)
        if (pcLogged) writer.session(dir, PC_SESSION, localFiles(pcDir))
        val pcTask = log.taskId.takeIf { pcLogged }
        val phoneTask = (ran as? Ran.Done)?.result?.phoneTask
        val session =
            keepingTasks(phoneTask, pcTask) {
                val pulled = phoneTask?.let { logs.session(it, before) }
                pulled?.let { writer.session(dir, PHONE_SESSION, it) }
                logs.audit()?.let { audit ->
                    val lines =
                        auditLines(audit).filter {
                            it !in auditBefore &&
                                auditTaskOf(it) in setOf(null, phoneTask?.value)
                        }
                    writer.audit(dir, lines.joinToString("") { "$it\n" }.encodeToByteArray())
                }
                pulled
            }
        val invalid =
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

                phoneTask != null && session == null -> {
                    val missing = "the phone's log of its task ${phoneTask.value} was not found"
                    HarnessInvalid(HarnessError.DEVICE_LOST, missing)
                }

                else -> {
                    null
                }
            }
        return RunOutcome(RunRecord(wallMs, invalid, phoneTask, pcTask), invalid?.detail)
    }

    /** Runs [task] as the computer's task of [log]; how it ended, or why it could not run. */
    private suspend fun ran(
        task: Task,
        log: RunLog,
        onLimit: (ModelError) -> Unit,
    ): Ran {
        val limits = task.limits
        val computerTask =
            ComputerTask(task.withWeb(runs.webPort), task.level, task.unattended, limits.steps, limits.timeoutS.seconds)
        return try {
            Ran.Done(
                coroutineScope {
                    val answering = if (task.unattended) null else launch { answer(runs.standIn(task)) }
                    try {
                        computer.run(computerTask, log, onLimit)
                    } finally {
                        answering?.cancel()
                    }
                },
            )
        } catch (mismatch: BuildMismatchException) {
            // The phone is not this checkout's build: no run of the batch can count.
            Ran.Failed(HarnessInvalid(HarnessError.VERSIONS_DIFFER, oneLine(mismatch.message.orEmpty())))
        } catch (lost: IOException) {
            // The phone's tool server stopped answering: the batch cannot go on.
            val detail = oneLine("the phone's tool server failed: ${lost.message}")
            Ran.Failed(HarnessInvalid(HarnessError.DEVICE_LOST, detail))
        }
    }

    /** Answers the phone's prompts until cancelled, each once. */
    private suspend fun answer(answerer: PromptAnswerer) {
        val answered = mutableSetOf<PromptId>()
        while (true) {
            answerer.answer(answered)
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
