package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.AppDir
import dev.phoneagent.eval.device.AppFile
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.RunAsLs
import dev.phoneagent.eval.device.RunAsTar
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.log
import dev.phoneagent.eval.mcp.McpException
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.task.TEST_DEVICE
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** Mode B in a batch: the budget given and spent, the log pulled, and a limit in it stops the batch. */
class PhoneModeRunnerTest {
    @TempDir
    lateinit var runs: Path

    private var runId = 0
    private var budget = RequestBudget(LIMIT)
    private var tools = FakeTaskTools()

    /** One run whose phone log holds [records] (none: no log), the phone reporting [reports] in turn. */
    private fun run(
        records: List<SessionRecord>?,
        vararg reports: TaskReport = arrayOf(done(4), done(4)),
        listedAfter: AdbOutput? = null,
        tar: AdbOutput? = null,
        phone: (FakeTaskTools) -> Unit = {},
    ): Pair<RunOutcome, Path> {
        val adb = FakeAdb()
        // No log: no session is made in the meantime.
        adb.answer(LS, out("old\n"), listedAfter ?: out(if (records == null) "old\n" else "old\nnew\n"))
        if (records != null) adb.answer(TAR, tar ?: AdbOutput(0, session(records), ""))
        tools = FakeTaskTools()
        reports.forEach(tools::next)
        phone(tools)
        val writer = RunWriter.create(runs, "20261122T010203Z-a1b2c${runId++}", REDACTION)
        val dir = writer.runDir("t", RunMode.B, 1)
        val runner =
            PhoneModeRunner(
                tools,
                BatchRuns(writer, PhoneLogs(adb), budget, {
                    PromptAnswerer {
                        _,
                        _,
                        ->
                    }
                }, WEB_PORT),
                WAIT_MS,
                imports = null,
            )
        return runBlocking { runner.run(appsTask("browser"), dir) } to dir
    }

    @Test
    fun `a task gets the requests left, spends what it sent, and its log is pulled`() {
        val (outcome, dir) = run(log { start() })
        assertEquals(RunOutcome(RunRecord(outcome.record.wallMs, null, TaskId(TASK), null, null), null), outcome)
        assertEquals(listOf("run 做点什么 false 25", "status $TASK"), tools.calls)
        assertEquals(LIMIT - 4, budget.left)
        assertTrue(dir.resolve("$PHONE_SESSION/session.jsonl").exists())
    }

    @Test
    fun `a task that sends more than the batch had left is cancelled, and makes the run not count`() {
        budget = RequestBudget(3)
        val (outcome, _) =
            run(
                log { start() },
                report(TaskReport.State.RUNNING, 5),
                report(TaskReport.State.STOPPED, 5),
                report(TaskReport.State.STOPPED, 5),
            )
        val over = "the phone's task sent 5 requests, more than the batch's 3 left"
        assertEquals(HarnessInvalid(HarnessError.RATE_LIMITED, over), outcome.record.harnessInvalid)
        assertEquals(over, outcome.stop)
        assertEquals(listOf("run 做点什么 false 25", "cancel $TASK", "status $TASK"), tools.calls)
        assertEquals(0, budget.left)
    }

    @Test
    fun `a task that ended by itself counts with all the requests it had, and not with one more`() {
        for ((sent, counts) in listOf(2 to true, 3 to true, 4 to false)) {
            budget = RequestBudget(3)
            val (outcome, _) = run(log { start() }, report(TaskReport.State.RUNNING, 0), done(sent), done(sent))
            val over = "the phone's task sent $sent requests, more than the batch's 3 left"
            val invalid = HarnessInvalid(HarnessError.RATE_LIMITED, over).takeUnless { counts }
            assertEquals(
                RunOutcome(RunRecord(outcome.record.wallMs, invalid, TaskId(TASK), null, null), invalid?.detail),
                outcome,
                "$sent",
            )
            assertEquals(listOf("run 做点什么 false 25", "await $TASK $WAIT_MS", "status $TASK"), tools.calls, "$sent")
        }
    }

    @Test
    fun `a task still running with all the requests it had is cancelled, and makes the run not count`() {
        budget = RequestBudget(3)
        val (outcome, _) =
            run(
                log { start() },
                report(TaskReport.State.RUNNING, 2),
                report(TaskReport.State.RUNNING, 3),
                report(TaskReport.State.STOPPED, 3),
                report(TaskReport.State.STOPPED, 3),
            )
        val used = "the phone's task used the batch's 3 requests left and was cancelled"
        assertEquals(
            RunRecord(
                outcome.record.wallMs,
                HarnessInvalid(HarnessError.RATE_LIMITED, used),
                TaskId(TASK),
                null,
                HarnessStop.REQUESTS,
            ),
            outcome.record,
        )
        assertEquals(used, outcome.stop)
        assertEquals(listOf("run 做点什么 false 25", "await $TASK $WAIT_MS", "cancel $TASK", "status $TASK"), tools.calls)
        assertEquals(0, budget.left)
    }

    @Test
    fun `a log that sent more than the report says is what the budget spends`() {
        budget = RequestBudget(3)
        val (outcome, _) =
            run(
                log {
                    start()
                    repeat(4) { assistant(Part.Text("好")) }
                },
                done(2),
                done(2),
            )
        val over = "the phone's task sent 4 requests, more than the batch's 3 left"
        assertEquals(HarnessInvalid(HarnessError.RATE_LIMITED, over), outcome.record.harnessInvalid)
        assertEquals(0, budget.left)
    }

    @Test
    fun `a task sent the most any of its reports gave, a later report giving fewer notwithstanding`() {
        val running = report(TaskReport.State.RUNNING, 0)
        val pastSteps = report(TaskReport.State.RUNNING, 1, steps = 26)
        val reports =
            mapOf(
                "start" to listOf(report(TaskReport.State.RUNNING, 6), done(2), done(2)),
                "wait" to listOf(running, done(6), done(2)),
                "cancel" to listOf(running, pastSteps, report(TaskReport.State.STOPPED, 6), done(2)),
                "status" to listOf(running, done(2), done(6)),
            )
        val spent =
            reports.mapValues { (_, given) ->
                budget = RequestBudget(LIMIT)
                run(log { start() }, *given.toTypedArray())
                budget.spent to budget.isUncounted
            }
        assertEquals(reports.mapValues { 6 to false }, spent)
    }

    @Test
    fun `a task that sent more than it had by a wait does not count when its status says less`() {
        budget = RequestBudget(3)
        val (outcome, _) = run(log { start() }, report(TaskReport.State.RUNNING, 0), done(4), done(2))
        val over = "the phone's task sent 4 requests, more than the batch's 3 left"
        assertEquals(HarnessInvalid(HarnessError.RATE_LIMITED, over), outcome.record.harnessInvalid)
        assertEquals(4, budget.spent)
    }

    @Test
    fun `the phone lost while the log is pulled spends what the reports said, the rest unknown`() {
        val offline = out("", exit = 1, stderr = "error: device offline")
        assertThrows<RunLostException> { run(log { start() }, done(4), done(4), listedAfter = offline) }
        assertEquals(4 to true, budget.spent to budget.isUncounted)
    }

    @Test
    fun `no log to read spends what the reports said, the rest unknown`() {
        run(null, done(3), done(3))
        assertEquals(3 to true, budget.spent to budget.isUncounted)
    }

    @Test
    fun `the phone lost while the task runs spends what its reports said, the cancel's too, the rest unknown`() {
        val running = report(TaskReport.State.RUNNING, 2)
        assertThrows<RunLostException> {
            run(log { start() }, running, report(TaskReport.State.STOPPED, 3)) { it.onAwait = DROPPED }
        }
        assertEquals(3 to true, budget.spent to budget.isUncounted)
    }

    @Test
    fun `task_run with no answer leaves the task's requests unknown`() {
        assertThrows<McpException> { run(log { start() }) { it.onRun = DROPPED } }
        assertEquals(0 to true, budget.spent to budget.isUncounted)
    }

    @Test
    fun `a task the harness cancelled past its steps counts, and its record says why`() {
        val (outcome, _) =
            run(
                log { start() },
                report(TaskReport.State.RUNNING, 3, steps = 26),
                report(TaskReport.State.STOPPED, 3, steps = 26),
                report(TaskReport.State.STOPPED, 3, steps = 26),
            )
        assertEquals(
            RunOutcome(RunRecord(outcome.record.wallMs, null, TaskId(TASK), null, HarnessStop.STEPS), null),
            outcome,
        )
        assertEquals(listOf("run 做点什么 false 25", "cancel $TASK", "status $TASK"), tools.calls)
    }

    @Test
    fun `a report that ended otherwise than its log makes the run not count and stops the batch`() {
        val ended =
            log {
                start()
                add(TurnStarted(1))
                assistant(Part.Text("完成了"))
                turnEnd(TurnEndReason.COMPLETED)
            }
        val completed = done(1).copy(turnEnd = TurnEndReason.COMPLETED, answer = "完成了")
        val (same, _) = run(ended, completed, completed)
        assertEquals(RunOutcome(RunRecord(same.record.wallMs, null, TaskId(TASK), null, null), null), same)
        val differs = "the phone's report of how its task ended differs from its log"
        for (report in listOf(completed.copy(answer = "别的"), completed.copy(turnEnd = TurnEndReason.LIMIT))) {
            val (outcome, _) = run(ended, report, report)
            assertEquals(HarnessInvalid(HarnessError.REPORT_DIFFERS, differs), outcome.record.harnessInvalid, "$report")
            assertEquals(differs, outcome.stop)
        }
    }

    @Test
    fun `a rate limit or a spent quota in the log makes the run not count and stops the batch`() {
        for (kind in listOf(ModelErrorKind.RATE_LIMITED, ModelErrorKind.QUOTA_EXCEEDED)) {
            val (outcome, _) =
                run(
                    log {
                        start()
                        add(AssistantAttempt(1, kind, "429"))
                    },
                )
            assertEquals(HarnessError.RATE_LIMITED, outcome.record.harnessInvalid?.code, kind.name)
            assertEquals("the phone's task failed a request: $kind", outcome.stop)
        }
    }

    @Test
    fun `a retry stops the batch, and a failure that is no limit does not`() {
        val (retried, _) =
            run(
                log {
                    start()
                    add(RequestRetry(2, 500, ModelErrorKind.SERVER))
                },
            )
        assertNull(retried.record.harnessInvalid)
        assertEquals("the phone's task retried a request after SERVER, which a batch must not", retried.stop)
        val (failed, _) =
            run(
                log {
                    start()
                    add(AssistantAttempt(1, ModelErrorKind.SERVER, "500"))
                },
            )
        assertEquals(RunOutcome(failed.record, null), failed)
    }

    @Test
    fun `a log core cannot read stops nothing, and the judge reports it`() {
        val adb = FakeAdb()
        adb.answer(LS, out("old\n"), out("old\nnew\n"))
        val header = SessionCodec().encodeHeader(header()) + "\n"
        val broken = tar(entry("sessions/new/session.jsonl", data = (header + "not json\n").toByteArray()))
        adb.answer(TAR, AdbOutput(0, broken, ""))
        tools.next(done(1))
        tools.next(done(1))
        val writer = RunWriter.create(runs, "20261122T010203Z-abcdef", REDACTION)
        val dir = writer.runDir("t", RunMode.B, 1)
        val runner =
            PhoneModeRunner(
                tools,
                BatchRuns(writer, PhoneLogs(adb), budget, {
                    PromptAnswerer {
                        _,
                        _,
                        ->
                    }
                }, WEB_PORT),
                WAIT_MS,
                imports = null,
            )
        val outcome = runBlocking { runner.run(appsTask("browser"), dir) }
        assertEquals(RunOutcome(RunRecord(outcome.record.wallMs, null, TaskId(TASK), null, null), null), outcome)
    }

    @Test
    fun `a run whose device cannot be described for the import counts all the same, and the log says so`() {
        val adb = FakeAdb()
        adb.answer(LS, out("old\n"), out("old\nnew\n"))
        adb.answer(TAR, AdbOutput(0, session(log { start() }), ""))
        adb.answer(line(Getprop("ro.boot.qemu")), "1\n")
        repeat(2) { tools.next(done(1)) }
        val writer = RunWriter.create(runs, "20261122T010203Z-fedcba", REDACTION)
        val dir = writer.runDir("t", RunMode.B, 1)
        val shared = BatchRuns(writer, PhoneLogs(adb), budget, { PromptAnswerer { _, _ -> } }, WEB_PORT)
        val capabilities = ModelCapabilities(tools = true, vision = false, contextTokens = 128_000)
        val imports = ImportManifests(adb, TEST_DEVICE, "0123456789abcdef0123456789abcdef01234567", capabilities)
        val outcome =
            runBlocking { PhoneModeRunner(tools, shared, WAIT_MS, imports).run(appsTask("browser"), dir) }
        assertEquals(null, outcome.stop)
        assertEquals(null, outcome.record.harnessInvalid)
        assertFalse(dir.resolve("$PHONE_SESSION/$IMPORT_MANIFEST").exists())
        val said = writer.root.resolve(HARNESS_LOG).readText()
        assertEquals(
            "the phone reported 1 requests of its task $TASK\n" +
                "live.json of t was not written: wm size printed no size\n",
            said,
        )
    }

    @Test
    fun `a phone waiting to be unlocked is not ready, so the task is cancelled and the batch stops`() {
        val locked = report(TaskReport.State.WAITING_FOR_USER, 1).copy(waitingFor = TaskReport.Waiting.UNLOCK)
        val (outcome, dir) =
            run(log { start() }, locked, report(TaskReport.State.STOPPED, 1), report(TaskReport.State.STOPPED, 1))
        val waited = "the phone's task waited for the phone to be unlocked"
        assertEquals(HarnessInvalid(HarnessError.DEVICE_NOT_READY, waited), outcome.record.harnessInvalid)
        assertEquals(waited, outcome.stop)
        assertEquals(listOf("run 做点什么 false 25", "cancel $TASK", "status $TASK"), tools.calls)
        assertTrue(dir.resolve("$PHONE_SESSION/session.jsonl").exists())
    }

    @Test
    fun `a log the harness cannot find makes the run not count and stops the batch`() {
        val (outcome, dir) = run(null)
        assertEquals(HarnessError.DEVICE_LOST, outcome.record.harnessInvalid?.code)
        assertEquals("the phone's log of its task $TASK was not found", outcome.stop)
        assertEquals(TaskId(TASK), outcome.record.phoneTaskId)
        assertFalse(dir.resolve(PHONE_SESSION).exists())
    }

    @Test
    fun `the phone lost once its task started is a lost run naming the task, cancelled first`() {
        val running = report(TaskReport.State.RUNNING, 0)
        val lost =
            assertThrows<RunLostException> {
                run(log { start() }, running, report(TaskReport.State.STOPPED, 0)) { it.onAwait = DROPPED }
            }
        assertEquals(TaskId(TASK), lost.phoneTaskId)
        assertNull(lost.pcTaskId)
        assertEquals("the link dropped", lost.cause.message)
        assertEquals(listOf("run 做点什么 false 25", "cancel $TASK"), tools.calls)
        val unanswered =
            assertThrows<RunLostException> {
                run(log { start() }, running) {
                    it.onAwait = DROPPED
                    it.onCancel = { throw McpException("no answer") }
                }
            }
        assertEquals(listOf("no answer"), unanswered.cause.suppressed.map { it.message })
    }

    @Test
    fun `the requests the phone reported are in the harness log when its log is no tar`() {
        assertThrows<HarnessException> { run(log { start() }, tar = out("run-as: unknown package\n")) }
        val log = runs.resolve("20261122T010203Z-a1b2c0/$HARNESS_LOG").readText()
        assertTrue("the phone reported 4 requests of its task $TASK" in log, log)
    }

    @Test
    fun `the phone lost while the task's log is pulled is a lost run naming the task`() {
        val offline = out("", exit = 1, stderr = "error: device offline")
        val lost = assertThrows<RunLostException> { run(log { start() }, listedAfter = offline) }
        assertEquals(TaskId(TASK), lost.phoneTaskId)
        assertTrue(lost.cause is AdbException, lost.cause.toString())
    }

    private companion object {
        const val TASK = "phone-task-1"
        const val LIMIT = 10
        const val WAIT_MS = 5_000L
        const val WEB_PORT = 8123
        val LS = line(RunAsLs(AppDir.SESSIONS))
        val TAR = line(RunAsTar(AppFile.Session(SessionId("new"))))
        val REDACTION = Redaction(listOf(Secret("never-written")))
        val DROPPED: () -> Unit = { throw McpException("the link dropped") }

        fun report(
            state: TaskReport.State,
            requests: Int,
            steps: Int = 2,
        ) = TaskReport(
            TaskId(TASK),
            state,
            null,
            TaskReport.Stop.USER.takeIf { state == TaskReport.State.STOPPED },
            null,
            null,
            steps,
            requests,
            1,
            1,
            null,
        )

        fun done(requests: Int) = report(TaskReport.State.DONE, requests)

        fun header() =
            SessionHeader(
                version = SessionFormat.CURRENT_VERSION,
                sessionId = SessionId("new"),
                taskId = TaskId(TASK),
                createdAt = 0,
            )

        fun session(records: List<SessionRecord>): ByteArray {
            val codec = SessionCodec()
            val text = (listOf(codec.encodeHeader(header())) + records.map(codec::encode)).joinToString("") { "$it\n" }
            return tar(entry("sessions/new/session.jsonl", data = text.toByteArray()))
        }
    }
}
