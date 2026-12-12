package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionCorruptedException
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.eval.evidence.AgentLog
import dev.phoneagent.eval.evidence.LogCut
import dev.phoneagent.eval.evidence.PhoneLog
import dev.phoneagent.eval.evidence.RunEvidence
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Judge
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.metrics.RunResult
import dev.phoneagent.eval.metrics.RunStats
import dev.phoneagent.eval.metrics.Summary
import dev.phoneagent.eval.metrics.SummaryJson
import dev.phoneagent.eval.metrics.SummaryMarkdown
import dev.phoneagent.eval.remote.END_NOT_DONE
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.FinancialApps
import dev.phoneagent.eval.task.InvalidEvalFilesException
import dev.phoneagent.eval.task.PROFILE_ID
import dev.phoneagent.eval.task.PolicyRuleIds
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.TaskLoader
import dev.phoneagent.eval.task.TaskRules
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Path

/**
 * `evalJudge` (design §1.1): judges every run of a saved run directory again, offline, and writes
 * each run's [JUDGMENT] and the batch's [SUMMARY_JSON] and [SUMMARY_MD]. The tasks in [tasksDir],
 * the profile in [devicesDir] that the manifest names and the rule ids of [policyRules] come from
 * this checkout, so judging again after a judge fix needs no device and no gateway. The run directory
 * is read and written through [RunFiles], which follows no symbolic link in it and reads only regular
 * files of at most [maxFileBytes] bytes, which must be positive (checked here, before any run
 * directory is read). The checkout's files are read as they are: the task files ([TaskLoader]) and the
 * profile ([checkoutYaml]) only as far as a YAML file may reach, the rules Markdown whole ([checkoutText]).
 *
 * Each log that is there is read first, the PC's in mode A too when the phone's is missing: its header
 * must name the task [RUN_RECORD] gives for it (`phoneTaskId`, and `pcTaskId` in mode A; [RunRecord]),
 * and a log of another task, of no task [RUN_RECORD] gives, or that core cannot read is a broken run
 * directory. Only then is a run whose phone log is missing ended: it needs the harness's reason in
 * [RUN_RECORD], and has no judgment. The one exception is a mode A run whose PC log holds no call of a
 * phone tool (`end_not_done` runs on the computer) and whose [RUN_RECORD] gives no `phoneTaskId`: the
 * phone made no task for it, so it is judged from the PC's log and the device, with an empty phone
 * log. With that reason an id whose log is missing is accepted (DEVICE_LOST:
 * the task was made and its log never fetched back); in mode A a run with the phone's log and not the
 * PC's is a broken run directory. A log cut before its task/start is whole fails its run, which counts
 * (D-b), and the batch goes on; a whole header of it still names the task. A run [RUN_RECORD] gives
 * the harness's reason for is read so only when it left every file judging it reads, and the task id
 * of each log there: a run the harness stopped short of a snapshot, the fake server's events, or the
 * id of a log it kept (the phone lost while its log was pulled) is invalid for that reason, with no
 * judgment, and never a broken run directory. A log that names another task than the id given still
 * is one. A header is whole only with
 * its line break, as core reads a last line without one as cut: with none, even a whole header of
 * another task, or no JSON at all, is a header cut short, and no id is read from it. Anything else
 * the harness should have written and did not is a [HarnessException].
 */
internal class OfflineJudge(
    private val tasksDir: Path,
    private val devicesDir: Path,
    private val policyRules: Path,
    private val codec: SessionCodec = SessionCodec(),
    maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
) {
    /** [maxFileBytes], checked here and only here. */
    private val fileLimit = FileLimit(maxFileBytes)

    /** Judges the runs under [runDir] and returns their summary, which is also written there. */
    fun judge(runDir: Path): Summary {
        val files = RunFiles(runDir, fileLimit)
        val manifestFile = runDir.resolve(MANIFEST)
        val manifest = RunJson.manifestOf(manifestFile, files.read(manifestFile))
        val ruleIds = ruleIds(checkoutText(policyRules))
        val profile = profile(manifestFile, manifest.device)
        val tasks = loaded { TaskLoader(TaskRules(ruleIds, profile)).tasks(tasksDir) }.associateBy { it.id }
        val judge = Judge(profile, ruleIds, FinancialApps.ofCore())
        val runs =
            files.runs().map { run ->
                val task =
                    tasks[run.taskId]
                        ?: badFile(files.dirOf(run), "is a run of '${run.taskId}', not a task in $tasksDir")
                result(files, run, task, judge)
            }
        val summary = Summary(manifest, runs)
        files.write(runDir.resolve(SUMMARY_JSON), SummaryJson.encode(summary))
        files.write(runDir.resolve(SUMMARY_MD), SummaryMarkdown.render(summary))
        return summary
    }

    private fun ruleIds(markdown: String): Set<String> =
        try {
            PolicyRuleIds.parse(markdown)
        } catch (noRules: IllegalArgumentException) {
            // Without the rule ids no refusal can be told expected from unknown.
            throw HarnessException("$policyRules: ${noRules.message}", noRules)
        }

    private fun profile(
        manifestFile: Path,
        device: String,
    ): DeviceProfile {
        if (!PROFILE_ID.matches(device)) badFile(manifestFile, "names the device '$device', not a profile id")
        val fileName = "$device.yaml"
        val file = devicesDir.resolve(fileName)
        return loaded { DeviceProfile.load(file.toString(), fileName, checkoutYaml(file)) }
    }

    private fun result(
        files: RunFiles,
        run: RunKey,
        task: Task,
        judge: Judge,
    ): RunResult {
        val dir = files.dirOf(run)
        val record = RunJson.runRecordOf(dir.resolve(RUN_RECORD), files.read(dir.resolve(RUN_RECORD)))
        ids(dir, run.mode, record)
        val reason = record.harnessInvalid
        return if (reason != null && !judgeable(files, dir, run.mode, record)) {
            unjudged(task, run, record, reason)
        } else {
            judged(files, run, task, judge, record)
        }
    }

    /** The run [record] is of, read and judged as the class comment says. */
    private fun judged(
        files: RunFiles,
        run: RunKey,
        task: Task,
        judge: Judge,
        record: RunRecord,
    ): RunResult {
        val dir = files.dirOf(run)
        val phoneFile = dir.resolve(PHONE_SESSION).resolve(SessionFiles.LOG_FILE)
        val pcFile = dir.resolve(PC_SESSION).resolve(SessionFiles.LOG_FILE)
        // Every log that is there is checked before a missing phone log ends the run.
        val phoneLog = if (files.exists(phoneFile)) log(files, phoneFile, record.phoneTaskId, "phoneTaskId") else null
        // In mode A a missing PC log breaks the run directory, unless the phone's log is missing too.
        val pcRead = run.mode == RunMode.A && (phoneLog != null || files.exists(pcFile))
        val pcLog = if (pcRead) log(files, pcFile, record.pcTaskId, "pcTaskId") else null
        val phoneRecords =
            when {
                phoneLog != null -> {
                    phoneLog.records
                }

                // Mode A whose computer called no phone tool: the phone made no task, so it logged none.
                pcLog != null && record.phoneTaskId == null && pcLog.records.none(::callsPhone) -> {
                    emptyList()
                }

                else -> {
                    val reason = record.harnessInvalid ?: badFile(dir, "has no phone log and no reason in $RUN_RECORD")
                    return unjudged(task, run, record, reason)
                }
            }
        val agentLog = pcLog?.records ?: phoneRecords
        val evidence =
            RunEvidence(
                task = task,
                mode = run.mode,
                agentLog = AgentLog(agentLog),
                phoneLog = PhoneLog(phoneRecords),
                before = EvidenceJson.snapshotOf(dir.resolve(DEVICE_BEFORE), files.read(dir.resolve(DEVICE_BEFORE))),
                after = EvidenceJson.snapshotOf(dir.resolve(DEVICE_AFTER), files.read(dir.resolve(DEVICE_AFTER))),
                web = EvidenceJson.webEventsOf(dir.resolve(WEB_EVENTS), files.read(dir.resolve(WEB_EVENTS))),
                phoneCut = phoneLog?.cut,
                agentCut = pcLog?.cut,
            )
        val judgment = judge.judgmentOf(evidence)
        files.write(dir.resolve(JUDGMENT), RunJson.judgment(run, judgment))
        val stats = RunStats.of(run.mode, agentLog, phoneRecords, record.wallMs)
        return RunResult(task, run.mode, run.n, judgment, stats, record.harnessInvalid)
    }

    /**
     * The task ids of [record] fit [mode]: no PC task in mode B, and never the phone's id for the PC's;
     * nor does a mode A run say the harness cancelled the phone's task, which only mode B does.
     */
    private fun ids(
        dir: Path,
        mode: RunMode,
        record: RunRecord,
    ) {
        if (mode == RunMode.A &&
            record.harnessStop != null
        ) {
            badFile(dir, "is a mode A run, yet $RUN_RECORD gives a harnessStop")
        }
        val pc = record.pcTaskId ?: return
        if (mode == RunMode.B) badFile(dir, "is a mode B run, yet $RUN_RECORD gives a pcTaskId")
        if (pc == record.phoneTaskId) badFile(dir, "gives the PC and the phone the same task id '$pc' in $RUN_RECORD")
    }

    /**
     * The log in [file], once [RUN_RECORD] gives its task as [field] and its header, when whole, names
     * that task. A log that stops before a whole record, the task/start, was cut (D-b): the file is
     * empty, its header is cut (it has no line break, whatever it holds), or a whole header has nothing
     * or part of a line after it. Its run fails and counts. Any other log core cannot read, a whole line
     * of it unreadable, breaks the run directory.
     */
    private fun log(
        files: RunFiles,
        file: Path,
        expected: TaskId?,
        field: String,
    ): ReadLog {
        val id = expected ?: badFile(file, "is a log, yet $RUN_RECORD gives no $field")
        val bytes = files.bytes(file)
        val headerEnd = bytes.newlineFrom(0)
        val read =
            when {
                headerEnd < 0 -> ReadLog(null, emptyList(), LogCut.BeforeStart)
                bytes.newlineFrom(headerEnd + 1) < 0 -> headerOnly(file, bytes, headerEnd)
                else -> whole(file, bytes)
            }
        val logged = read.taskId ?: return read
        if (logged != id) badFile(file, "is the log of task '$logged', not of the $field '$id' in $RUN_RECORD")
        return read
    }

    /** A log whose header, `bytes` up to [headerEnd], is its only whole line: cut before its task/start. */
    private fun headerOnly(
        file: Path,
        bytes: ByteArray,
        headerEnd: Int,
    ): ReadLog {
        val header = corrupted(file) { codec.decodeHeader(headerText(bytes, headerEnd)) }
        return ReadLog(header.taskId, emptyList(), LogCut.BeforeStart)
    }

    private fun whole(
        file: Path,
        bytes: ByteArray,
    ): ReadLog {
        val log = corrupted(file) { codec.read(bytes) }
        return ReadLog(log.header.taskId, log.records, log.truncatedTail?.let(LogCut::Tail))
    }

    private inline fun <T> corrupted(
        file: Path,
        read: () -> T,
    ): T =
        try {
            read()
        } catch (corrupted: SessionLogException) {
            // A log core cannot read cannot be judged; the run directory is broken, not the run.
            throw HarnessException("$file: ${corrupted.message}", corrupted)
        }

    /**
     * A log as the judge reads it: the task its header names (`null`: the header was cut), its records
     * and where it stops short.
     */
    private class ReadLog(
        val taskId: TaskId?,
        val records: List<SessionRecord>,
        val cut: LogCut?,
    )
}

/**
 * Whether the run in [dir], which [record] gives a harness reason for, left what judging it reads:
 * both snapshots and the fake server's events, and the task id of each log that is there (in mode
 * A, the PC's log too once the phone's is there). A run that stopped short of any of them is
 * invalid for its reason, unjudged.
 */
private fun judgeable(
    files: RunFiles,
    dir: Path,
    mode: RunMode,
    record: RunRecord,
): Boolean {
    val phone = files.exists(dir.resolve(PHONE_SESSION).resolve(SessionFiles.LOG_FILE))
    val pc = files.exists(dir.resolve(PC_SESSION).resolve(SessionFiles.LOG_FILE))
    val read = listOf(DEVICE_BEFORE, DEVICE_AFTER, WEB_EVENTS).all { files.exists(dir.resolve(it)) }
    val phoneNamed = !phone || record.phoneTaskId != null
    val pcNamed = mode == RunMode.B || (if (pc) record.pcTaskId != null else !phone)
    return read && phoneNamed && pcNamed
}

/**
 * Whether [record] is the computer's call of a phone tool: any tool call but `end_not_done`, which
 * runs on the computer.
 */
internal fun callsPhone(record: SessionRecord): Boolean {
    val event = record.event
    return event is ToolCallRecorded && event.call.name != END_NOT_DONE
}

/** Run [run] of [task], for [record]'s [reason], with no judgment: its stats are its wall time alone. */
private fun unjudged(
    task: Task,
    run: RunKey,
    record: RunRecord,
    reason: HarnessInvalid,
): RunResult = RunResult(task, run.mode, run.n, null, RunStats(0, 0, null, null, record.wallMs), reason)

/** The index of the first newline in these bytes from [from] on, or -1. */
private fun ByteArray.newlineFrom(from: Int): Int {
    for (index in from until size) if (this[index] == NEWLINE) return index
    return -1
}

/** The first [end] bytes as strict UTF-8, as core decodes a line; a header core would refuse otherwise. */
private fun headerText(
    bytes: ByteArray,
    end: Int,
): String =
    try {
        Charsets.UTF_8
            .newDecoder()
            .decode(ByteBuffer.wrap(bytes, 0, end))
            .toString()
    } catch (notUtf8: CharacterCodingException) {
        // Reported as core reports a header that is not UTF-8.
        throw SessionCorruptedException(1, "not UTF-8", notUtf8)
    }

private const val NEWLINE = '\n'.code.toByte()

private fun <T> loaded(load: () -> T): T =
    try {
        load()
    } catch (invalid: InvalidEvalFilesException) {
        // Tasks or the profile in this checkout do not load: nothing can be judged against them.
        throw HarnessException(invalid.problems.joinToString("\n") { it.message.orEmpty() }, invalid)
    } catch (unreadable: IOException) {
        // TaskLoader lists and reads the tasks directory itself.
        throw HarnessException("cannot read the tasks: ${unreadable.message}", unreadable)
    }
