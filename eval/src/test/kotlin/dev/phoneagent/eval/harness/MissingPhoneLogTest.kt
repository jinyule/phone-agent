package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Mode A runs whose phone log is missing, read from run directories on disk. With the harness's
 * reason the run does not count and its PC log is not read, whatever task it names or whether it is
 * a log at all; ids of logs that are missing are accepted then too: the task was made and its log
 * could not be fetched. Without a reason a missing phone log is a broken run directory.
 */
class MissingPhoneLogTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun aPcLogLeftAloneIsNotReadWhenTheHarnessGivesAReason() {
        val cells =
            mapOf(
                "pc-only-ids-match" to Cell(),
                "pc-only-pc-id-wrong" to Cell(record = LOST.copy(pcTaskId = OTHER)),
                "pc-only-pc-id-null" to Cell(record = LOST.copy(pcTaskId = null)),
                "pc-only-header-is-phone-task" to Cell(pcHeader = PHONE_TASK),
                "pc-only-not-a-log" to Cell(pcText = "not a session log\n"),
            )
        val outcomes = cells.mapValues { (name, cell) -> judged(name, cell) }
        assertEquals(cells.mapValues { "INVALID device-lost" }, outcomes)
    }

    @Test
    fun idsOfLogsThatAreMissingAreAcceptedWithAReasonOnly() {
        val outcomes =
            mapOf(
                "no-logs-ids-set" to judged("no-logs-ids-set", Cell(pc = false)),
                "pc-only-no-reason" to judged("pc-only-no-reason", Cell(record = LOST.copy(harnessInvalid = null))),
            )
        assertEquals(
            mapOf(
                "no-logs-ids-set" to "INVALID device-lost",
                "pc-only-no-reason" to
                    "${root.resolve("pc-only-no-reason").resolve(RUN)} has no phone log and no reason in run.json",
            ),
            outcomes,
        )
    }

    /** Judges the mode A run of [cell] in a batch of its own, [name]: its outcome and reason, or what was thrown. */
    private fun judged(
        name: String,
        cell: Cell,
    ): String {
        val runs = Files.createDirectories(root.resolve(name))
        val dir = RunDirWriter(runs).run(READ_TASK, phone = null, RunSpec(mode = RunMode.A, record = cell.record))
        if (cell.pc) {
            writeLog(dir.resolve(PC_SESSION), cell.pcHeader, answered("Android 16"))
            cell.pcText?.let { Files.writeString(dir.resolve(PC_SESSION).resolve(SessionFiles.LOG_FILE), it) }
        }
        return try {
            judge
                .judge(runs)
                .runs
                .single()
                .let { "${it.outcome} ${it.invalid}" }
        } catch (broken: HarnessException) {
            // A broken run directory stops the batch; what it says names the file.
            broken.message.orEmpty()
        }
    }

    /**
     * A mode A run with no phone log: its [record], and a PC log when [pc], with header [pcHeader] or
     * text [pcText].
     */
    private data class Cell(
        val record: RunRecord = LOST,
        val pc: Boolean = true,
        val pcHeader: TaskId = PC_TASK,
        val pcText: String? = null,
    )
}

/** The run.json of a mode A run whose device went away: both ids, and the harness's reason. */
private val LOST =
    record(RunMode.A, harnessInvalid = HarnessInvalid(HarnessError.DEVICE_LOST, "the phone went offline mid-task"))
private val OTHER = TaskId("t-pc-other")
private val RUN = Path.of(READ_TASK, "a-1")
