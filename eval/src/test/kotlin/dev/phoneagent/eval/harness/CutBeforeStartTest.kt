package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.metrics.SummaryJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * Logs cut before their task/start is whole, read from a run directory on disk (D-b): the writer was
 * killed while writing, so the run fails and counts, and the batch goes on. A log whose whole lines
 * are corrupted still breaks the run directory.
 */
class CutBeforeStartTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun aPhoneLogCutBeforeItsTaskStartFailsTheRunInEveryShape() {
        val shapes =
            mapOf<String, (ByteArray) -> ByteArray>(
                "b1-header-and-half-the-start" to { log -> log.copyOf(headerEnd(log) + 1 + HALF_A_LINE) },
                "b2-half-the-header" to { log -> log.copyOf(headerEnd(log) / 2) },
                "b3-empty" to { ByteArray(0) },
                "b4-the-header-and-its-newline" to { log -> log.copyOf(headerEnd(log) + 1) },
            )
        val outcomes =
            shapes.map { (name, cut) ->
                val runs = Files.createDirectories(root.resolve(name))
                val dir = RunDirWriter(runs).run(READ_TASK, answered("Android 16"))
                cutLog(dir.resolve(PHONE_SESSION), cut)
                name to judged(runs, dir)
            }
        assertEquals(shapes.keys.map { it to Judged("fail", PHONE_CUT, incompleteLogs = 1) }, outcomes)
    }

    @Test
    fun inModeAAPcLogCutInItsTaskStartFailsTheRun() {
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, answered("Android 16"), RunSpec(mode = RunMode.A, pc = answered("Android 16")))
        cutLog(dir.resolve(PC_SESSION)) { log -> log.copyOf(headerEnd(log) + 1 + HALF_A_LINE) }
        assertEquals(Judged("fail", PC_CUT, incompleteLogs = 1), judged(root, dir))
    }

    @Test
    fun aBatchWhoseLastRunWasCutBeforeItsStartJudgesEveryRunAndWritesTheSummary() {
        val runs = RunDirWriter(root)
        val whole = runs.run(READ_TASK, answered("Android 16"), RunSpec(n = 1))
        val cut = runs.run(READ_TASK, answered("Android 16"), RunSpec(n = 2))
        cutLog(cut.resolve(PHONE_SESSION)) { log -> log.copyOf(headerEnd(log) + 1 + HALF_A_LINE) }
        val summary = judge.judge(root)
        assertEquals(listOf(Outcome.SUCCESS, Outcome.FAIL), summary.runs.map { it.outcome })
        assertEquals(listOf(true, true), listOf(whole, cut).map { it.resolve(JUDGMENT).exists() })
        assertEquals(SummaryJson.encode(summary), root.resolve(SUMMARY_JSON).readText())
        assertTrue("- runs with an incomplete log: 1\n" in root.resolve(SUMMARY_MD).readText())
    }

    @Test
    fun aCutLogStillNamesTheTaskRunJsonGivesWhereItsHeaderIsWhole() {
        val cases =
            listOf(
                Triple("another-task", RunSpec()) { dir: Path ->
                    "${logOf(dir)} is the log of task 't-other', not of the phoneTaskId 't-phone-1' in run.json"
                },
                Triple("no-phone-task-id", RunSpec(record = record().copy(phoneTaskId = null))) { dir: Path ->
                    "${logOf(dir)} is a log, yet run.json gives no phoneTaskId"
                },
            )
        val outcomes =
            cases.map { (name, spec, expected) ->
                val runs = Files.createDirectories(root.resolve(name))
                val dir = RunDirWriter(runs).run(READ_TASK, answered("Android 16"), spec)
                writeLog(dir.resolve(PHONE_SESSION), if (name == "another-task") OTHER else PHONE_TASK, answered("x"))
                cutLog(dir.resolve(PHONE_SESSION)) { log -> log.copyOf(headerEnd(log) + 1 + HALF_A_LINE) }
                name to (expected(dir) to runCatching { judge.judge(runs) }.exceptionOrNull()?.message)
            }
        assertEquals(
            outcomes.map { (name, pair) -> name to pair.first },
            outcomes.map { (name, pair) ->
                name to
                    pair.second
            },
        )
    }

    @Test
    fun aHeaderIsWholeOnlyWithItsLineBreak() {
        // Codex's N1 and wp04's N6: a header line with no line break is a header cut short, as core reads
        // a last line with none, so no task id is read from it, even when it is a whole header of another task.
        val shapes =
            mapOf<String, (ByteArray) -> ByteArray>(
                "another-task-no-line-break" to { log -> log.copyOf(headerEnd(log)) },
                "not-a-header-no-line-break" to { "not a header".toByteArray() },
                "another-task-with-its-line-break" to { log -> log.copyOf(headerEnd(log) + 1) },
            )
        val dirs = mutableMapOf<String, Path>()
        val outcomes =
            shapes.mapValues { (name, cut) ->
                val runs = Files.createDirectories(root.resolve(name))
                val dir = RunDirWriter(runs).run(READ_TASK, answered("Android 16"))
                dirs[name] = dir
                writeLog(dir.resolve(PHONE_SESSION), OTHER, answered("x"))
                cutLog(dir.resolve(PHONE_SESSION), cut)
                judged(runs, dir)
            }
        val another = logOf(dirs.getValue("another-task-with-its-line-break"))
        assertEquals(
            mapOf(
                "another-task-no-line-break" to Judged("fail", PHONE_CUT, incompleteLogs = 1),
                "not-a-header-no-line-break" to Judged("fail", PHONE_CUT, incompleteLogs = 1),
                "another-task-with-its-line-break" to
                    Judged(
                        "threw HarnessException: $another is the log of task 't-other', " +
                            "not of the phoneTaskId 't-phone-1' in run.json",
                        null,
                        null,
                    ),
            ),
            outcomes,
        )
    }

    @Test
    fun aHeaderCutOffNamesNoTaskButTheRunMustStillGiveOne() {
        val dir =
            RunDirWriter(
                root,
            ).run(READ_TASK, answered("Android 16"), RunSpec(record = record().copy(phoneTaskId = null)))
        cutLog(dir.resolve(PHONE_SESSION)) { log -> log.copyOf(headerEnd(log) / 2) }
        val failure = runCatching { judge.judge(root) }.exceptionOrNull()
        assertEquals("${logOf(dir)} is a log, yet run.json gives no phoneTaskId", failure?.message)
    }

    @Test
    fun wholeLinesThatAreNotALogStillBreakTheRunDirectory() {
        val shapes =
            mapOf<String, (ByteArray) -> ByteArray>(
                "header-not-json" to { "not a header\n".toByteArray() },
                "header-not-utf8" to {
                    byteArrayOf(
                        '{'.code.toByte(),
                        BAD_UTF8,
                        '}'.code.toByte(),
                        '\n'.code.toByte(),
                    )
                },
                "second-line-not-json" to
                    { log -> log.copyOf(headerEnd(log) + 1) + "not a record\n{\"seq\":".toByteArray() },
            )
        val outcomes =
            shapes.map { (name, spoil) ->
                val runs = Files.createDirectories(root.resolve(name))
                val dir = RunDirWriter(runs).run(READ_TASK, answered("Android 16"))
                cutLog(dir.resolve(PHONE_SESSION), spoil)
                val failure = runCatching { judge.judge(runs) }.exceptionOrNull()
                name to
                    (
                        failure is HarnessException &&
                            failure.message.orEmpty().startsWith("${logOf(dir)}: session log line")
                    )
            }
        assertEquals(shapes.keys.map { it to true }, outcomes)
    }

    /** What the judge wrote for the run in [dir] after judging [runs], or what it threw. */
    private fun judged(
        runs: Path,
        dir: Path,
    ): Judged {
        val failure = runCatching { judge.judge(runs) }.exceptionOrNull()
        if (failure != null) return Judged("threw ${failure.javaClass.simpleName}: ${failure.message}", null, null)
        val written = Json.parseToJsonElement(dir.resolve(JUDGMENT).readText()).jsonObject
        val summary = Json.parseToJsonElement(runs.resolve(SUMMARY_JSON).readText()).jsonObject
        return Judged(
            written.getValue("outcome").jsonPrimitive.content,
            written.text("incompleteLog"),
            summary
                .getValue("incompleteLogs")
                .jsonPrimitive.content
                .toInt(),
        )
    }

    private fun JsonObject.text(key: String): String? = getValue(key).jsonPrimitive.takeIf { it.isString }?.content

    /** The outcome and incompleteLog of a run's judge.json, and the summary's count of incomplete logs. */
    private data class Judged(
        val outcome: String,
        val incompleteLog: String?,
        val incompleteLogs: Int?,
    )
}

/** The bytes of the log in [sessionDir], replaced by [cut] of them. */
private fun cutLog(
    sessionDir: Path,
    cut: (ByteArray) -> ByteArray,
) {
    val file = sessionDir.resolve(SessionFiles.LOG_FILE)
    Files.write(file, cut(Files.readAllBytes(file)))
}

/** Where the header line of [log] ends: the index of its first newline. */
private fun headerEnd(log: ByteArray): Int = log.indexOf('\n'.code.toByte()).also { require(it > 0) }

private fun logOf(dir: Path): Path = dir.resolve(PHONE_SESSION).resolve(SessionFiles.LOG_FILE)

/** How many bytes of the task/start line a cut keeps: fewer than the line has. */
private const val HALF_A_LINE = 12
private const val BAD_UTF8: Byte = -1
private const val PHONE_CUT = "the phone's log was cut before its task/start"
private const val PC_CUT = "the PC's log was cut before its task/start"
private val OTHER = TaskId("t-other")
