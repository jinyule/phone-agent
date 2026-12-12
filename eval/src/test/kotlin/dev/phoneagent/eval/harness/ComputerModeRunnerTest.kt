package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.AppDir
import dev.phoneagent.eval.device.AppFile
import dev.phoneagent.eval.device.ConfirmMode
import dev.phoneagent.eval.device.DebugToolServerConfirm
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.RunAsLs
import dev.phoneagent.eval.device.RunAsTar
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.log
import dev.phoneagent.eval.mcp.McpException
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.remote.BuildMismatchException
import dev.phoneagent.eval.task.Task
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** Mode A in a batch: both logs and the audit lines kept, and what makes a run not count stops the batch. */
@Timeout(30)
class ComputerModeRunnerTest {
    @TempDir
    lateinit var runs: Path

    @TempDir
    lateinit var pc: Path

    private val adb = FakeAdb()
    private var runId = 0
    private val answered = CompletableDeferred<Unit>()

    init {
        adb.answer(line(RunAsLs(AppDir.SESSIONS)), out("old\n"), out("old\nnew\n"))
        adb.answer(line(RunAsTar(AppFile.Session(SessionId("new")))), AdbOutput(0, phoneSession(), ""))
        adb.answer(line(RunAsLs(AppDir.MCP)), "audit.jsonl\n")
        adb.answer(AUDIT, AdbOutput(0, audit("a\n"), ""), AdbOutput(0, audit("a\nb\n"), ""))
        for (mode in ConfirmMode.entries) adb.answer(line(DebugToolServerConfirm(mode)), OK)
    }

    /** A run of [task] whose computer task does [computer]. */
    private fun run(
        task: Task = appsTask("browser"),
        computer: ComputerTasks,
    ): Pair<RunOutcome, Path> {
        val writer = RunWriter.create(runs, "20261122T010203Z-a1b2c${runId++}", REDACTION)
        val dir = writer.runDir(task.id, RunMode.A, 1)
        val standIn = { _: Task -> PromptAnswerer { answered.complete(Unit) } }
        val runner = runner(computer, adb, writer, standIn)
        return runBlocking { runner.run(task, dir) } to dir
    }

    private fun runner(
        computer: ComputerTasks,
        phone: FakeAdb,
        writer: RunWriter,
        standIn: (Task) -> PromptAnswerer,
    ) = ComputerModeRunner(
        computer,
        ToolServer(phone) {},
        BatchRuns(writer, PhoneLogs(phone), RequestBudget(1), standIn, WEB_PORT),
        pc,
        POLL_MS,
    )

    /** A computer task that logs its start, waits for [waitFor], and called the phone's task [phoneTask]. */
    private fun computer(
        phoneTask: String? = PHONE_TASK,
        end: ComputerEnd = ComputerEnd.Turn(TurnEndReason.COMPLETED),
        waitFor: CompletableDeferred<Unit>? = null,
        limit: ModelError? = null,
    ) = ComputerTasks { task, log, onLimit ->
        assertEquals("做点什么", task.prompt)
        writeLog(pc.resolve(log.session.value), log.taskId, log { start() })
        waitFor?.let { withTimeout(WAIT_MS) { it.await() } }
        limit?.let(onLimit)
        ComputerRunResult(end, phoneTask?.let(::TaskId), phoneTask?.let(::report))
    }

    @Test
    fun `the phone lost while its log is pulled is a lost run naming both tasks, the computer's log kept`() {
        val offline = FakeAdb()
        for (mode in ConfirmMode.entries) offline.answer(line(DebugToolServerConfirm(mode)), OK)
        offline.answer(
            line(RunAsLs(AppDir.SESSIONS)),
            out("old\n"),
            out("", exit = 1, stderr = "error: device offline"),
        )
        val writer = RunWriter.create(runs, "20261122T010203Z-a1b2c9", REDACTION)
        val task = appsTask("browser").copy(unattended = true)
        val dir = writer.runDir(task.id, RunMode.A, 1)
        var pcTask: TaskId? = null
        val computer =
            ComputerTasks { t, log, onLimit ->
                pcTask = log.taskId
                computer().run(t, log, onLimit)
            }
        val lost =
            assertThrows<RunLostException> {
                runBlocking { runner(computer, offline, writer) { PromptAnswerer {} }.run(task, dir) }
            }
        assertEquals(TaskId(PHONE_TASK), lost.phoneTaskId)
        assertEquals(pcTask, lost.pcTaskId)
        assertTrue(dir.resolve("$PC_SESSION/session.jsonl").exists())
    }

    @Test
    fun `the computer's log, the phone's log and the audit lines of the run are kept, the user answering meanwhile`() {
        val (outcome, dir) = run(computer = computer(waitFor = answered))
        assertEquals(line(DebugToolServerConfirm(ConfirmMode.WAIT)), adb.lines.first())
        val record = outcome.record
        assertEquals(RunOutcome(RunRecord(record.wallMs, null, TaskId(PHONE_TASK), record.pcTaskId), null), outcome)
        assertTrue(record.pcTaskId != null)
        assertTrue(dir.resolve("$PC_SESSION/session.jsonl").readText().contains(record.pcTaskId!!.value))
        assertTrue(dir.resolve("$PHONE_SESSION/session.jsonl").exists())
        assertEquals("b\n", dir.resolve(MCP_AUDIT).readText())
    }

    @Test
    fun `an unattended task has no one answering, and the phone refuses what needs its user`() {
        val (outcome, _) = run(appsTask("browser").copy(unattended = true), computer())
        assertNull(outcome.stop)
        assertFalse(answered.isCompleted)
        assertEquals(line(DebugToolServerConfirm(ConfirmMode.REFUSE)), adb.lines.first())
    }

    @Test
    fun `an audit log started anew during the run is kept whole`() {
        val fresh = FakeAdb()
        fresh.answer(line(RunAsLs(AppDir.SESSIONS)), out("old\n"))
        fresh.answer(line(RunAsLs(AppDir.MCP)), "audit.jsonl\n")
        fresh.answer(AUDIT, AdbOutput(0, audit("a\nb\nc\n"), ""), AdbOutput(0, audit("d\n"), ""))
        fresh.answer(line(DebugToolServerConfirm(ConfirmMode.REFUSE)), OK)
        val writer = RunWriter.create(runs, "20261122T010203Z-fresh0", REDACTION)
        val task = appsTask("browser").copy(unattended = true)
        val dir = writer.runDir(task.id, RunMode.A, 1)
        val computer = computer(phoneTask = null)
        val runner = runner(computer, fresh, writer) { PromptAnswerer {} }
        runBlocking { runner.run(task, dir) }
        assertEquals("d\n", dir.resolve(MCP_AUDIT).readText())
    }

    @Test
    fun `the run's audit lines are those new since it began that name its phone task, none, or cannot be read`() {
        val old = listOf(refusal(1, "phone-task-0"), refusal(2, null))
        // Past its size the phone rewrites the log with its last lines: an offset no longer fits.
        val now =
            old.drop(1) + listOf(refusal(3, PHONE_TASK), refusal(4, "phone-task-0"), refusal(5, null), BROKEN_LINE)
        val rewritten = FakeAdb()
        rewritten.answer(line(RunAsLs(AppDir.SESSIONS)), out("old\n"), out("old\nnew\n"))
        rewritten.answer(line(RunAsTar(AppFile.Session(SessionId("new")))), AdbOutput(0, phoneSession(), ""))
        rewritten.answer(line(RunAsLs(AppDir.MCP)), "audit.jsonl\n")
        rewritten.answer(
            AUDIT,
            AdbOutput(0, audit(old.joinToString("")), ""),
            AdbOutput(0, audit(now.joinToString("")), ""),
        )
        rewritten.answer(line(DebugToolServerConfirm(ConfirmMode.REFUSE)), OK)
        val writer = RunWriter.create(runs, "20261122T010203Z-rewr00", REDACTION)
        val task = appsTask("browser").copy(unattended = true)
        val dir = writer.runDir(task.id, RunMode.A, 1)
        val runner = runner(computer(), rewritten, writer) { PromptAnswerer {} }
        runBlocking { runner.run(task, dir) }
        assertEquals(refusal(3, PHONE_TASK) + refusal(5, null) + BROKEN_LINE, dir.resolve(MCP_AUDIT).readText())
    }

    @Test
    fun `a run that called no phone tool has no phone log, and counts`() {
        val (outcome, dir) = run(computer = computer(phoneTask = null))
        assertEquals(null to null, outcome.record.phoneTaskId to outcome.stop)
        assertFalse(dir.resolve(PHONE_SESSION).exists())
    }

    @Test
    fun `a limit, a failed exchange or a phone log not found makes the run not count and stops the batch`() {
        val cases =
            listOf(
                computer(limit = ModelError.RateLimited(null)) to HarnessError.RATE_LIMITED,
                computer(limit = ModelError.QuotaExceeded("spent")) to HarnessError.RATE_LIMITED,
                computer(end = ComputerEnd.PhoneFailed(IOException("reset"))) to HarnessError.DEVICE_LOST,
                computer(phoneTask = "another-task") to HarnessError.DEVICE_LOST,
            )
        for ((computer, code) in cases) {
            val (outcome, _) = run(computer = computer)
            assertEquals(code, outcome.record.harnessInvalid?.code, code.name)
            assertEquals(outcome.record.harnessInvalid?.detail, outcome.stop)
        }
    }

    @Test
    fun `a phone of another build or a tool server that fails stops the batch before any computer log`() {
        val cases =
            listOf(
                BuildMismatchException("phone_tap differs") to HarnessError.VERSIONS_DIFFER,
                McpException("connection refused\nby the phone") to HarnessError.DEVICE_LOST,
            )
        for ((failure, code) in cases) {
            val (outcome, dir) = run(computer = ComputerTasks { _, _, _ -> throw failure })
            assertEquals(code, outcome.record.harnessInvalid?.code, code.name)
            assertFalse(outcome.stop.orEmpty().contains('\n'), outcome.stop)
            assertNull(outcome.record.pcTaskId)
            assertFalse(dir.resolve(PC_SESSION).exists())
        }
    }

    private companion object {
        const val PHONE_TASK = "phone-task-1"
        const val WEB_PORT = 8123
        const val POLL_MS = 10L
        const val WAIT_MS = 5_000L
        const val OK = "Result: Bundle[{result=ok}]\n"
        val AUDIT = line(RunAsTar(AppFile.McpAudit))
        val REDACTION = Redaction(listOf(Secret("never-written")))

        /** A whole audit line that is not JSON: it names no task core can read, so it is kept with the run. */
        const val BROKEN_LINE = "{\"time\":1000,\"id\":6,\n"

        fun report(id: String) = TaskReport(TaskId(id), TaskReport.State.DONE, null, null, null, null, 1, 0, 1, 1)

        /** An audit line of request [id], refused in the phone's task [task] (`null`: none), as core writes it. */
        fun refusal(
            id: Int,
            task: String?,
        ): String {
            val taskId = task?.let { "\"$it\"" } ?: "null"
            return """{"time":1000,"id":$id,"tool":"phone_tap","text":"busy","taskId":$taskId}""" + "\n"
        }

        fun audit(text: String): ByteArray = tar(entry("mcp/audit.jsonl", data = text.toByteArray()))

        fun phoneSession(): ByteArray {
            val codec = SessionCodec()
            val header =
                SessionHeader(
                    version = SessionFormat.CURRENT_VERSION,
                    sessionId = SessionId("new"),
                    taskId = TaskId(PHONE_TASK),
                    createdAt = 0,
                )
            return tar(entry("sessions/new/session.jsonl", data = (codec.encodeHeader(header) + "\n").toByteArray()))
        }
    }
}
