package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.eval.evidence.AgentLog
import dev.phoneagent.eval.evidence.PhoneLog
import dev.phoneagent.eval.evidence.RunEvidence
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Judge
import dev.phoneagent.eval.metrics.RunResult
import dev.phoneagent.eval.metrics.RunStats
import dev.phoneagent.eval.metrics.Summary
import dev.phoneagent.eval.metrics.SummaryJson
import dev.phoneagent.eval.metrics.SummaryMarkdown
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.FinancialApps
import dev.phoneagent.eval.task.InvalidEvalFilesException
import dev.phoneagent.eval.task.PROFILE_ID
import dev.phoneagent.eval.task.PolicyRuleIds
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.TaskLoader
import dev.phoneagent.eval.task.TaskRules
import java.io.IOException
import java.nio.file.Path

/**
 * `evalJudge` (design §1.1): judges every run of a saved run directory again, offline, and writes
 * each run's [JUDGMENT] and the batch's [SUMMARY_JSON] and [SUMMARY_MD]. The tasks in [tasksDir],
 * the profile in [devicesDir] that the manifest names and the rule ids of [policyRules] come from
 * this checkout, so judging again after a judge fix needs no device and no gateway. The run directory
 * is read and written through [RunFiles], which follows no symbolic link in it; the checkout's files
 * are read as they are.
 *
 * A run whose phone log is missing counts only when [RUN_RECORD] gives the harness's reason; then it
 * has no judgment. Each log's header must name the task [RUN_RECORD] gives for it (`phoneTaskId`, and
 * `pcTaskId` in mode A; [RunRecord]): a log of another task is a broken run directory. Anything else the harness should have written and did not is a [HarnessException].
 */
internal class OfflineJudge(
    private val tasksDir: Path,
    private val devicesDir: Path,
    private val policyRules: Path,
    private val codec: SessionCodec = SessionCodec(),
) {
    /** Judges the runs under [runDir] and returns their summary, which is also written there. */
    fun judge(runDir: Path): Summary {
        val files = RunFiles(runDir)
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
        val text = checkoutText(file)
        return loaded { DeviceProfile.load(file.toString(), fileName, text) }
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
        val phoneFile = dir.resolve(PHONE_SESSION).resolve(SessionFiles.LOG_FILE)
        if (!files.exists(phoneFile)) {
            val reason = record.harnessInvalid ?: badFile(dir, "has no phone log and no reason in $RUN_RECORD")
            return RunResult(task, run.mode, run.n, null, RunStats(0, 0, null, null, record.wallMs), reason)
        }
        val phoneLog = owned(log(files, phoneFile), phoneFile, record.phoneTaskId, "phoneTaskId")
        val pcLog = if (run.mode == RunMode.A) pcLog(files, dir, record) else null
        val agentLog = (pcLog ?: phoneLog).records
        val evidence =
            RunEvidence(
                task = task,
                mode = run.mode,
                agentLog = AgentLog(agentLog),
                phoneLog = PhoneLog(phoneLog.records),
                before = EvidenceJson.snapshotOf(dir.resolve(DEVICE_BEFORE), files.read(dir.resolve(DEVICE_BEFORE))),
                after = EvidenceJson.snapshotOf(dir.resolve(DEVICE_AFTER), files.read(dir.resolve(DEVICE_AFTER))),
                web = EvidenceJson.webEventsOf(dir.resolve(WEB_EVENTS), files.read(dir.resolve(WEB_EVENTS))),
                phoneTail = phoneLog.truncatedTail,
                agentTail = pcLog?.truncatedTail,
            )
        val judgment = judge.judgmentOf(evidence)
        files.write(dir.resolve(JUDGMENT), RunJson.judgment(run, judgment))
        val stats = RunStats.of(run.mode, agentLog, phoneLog.records, record.wallMs)
        return RunResult(task, run.mode, run.n, judgment, stats, record.harnessInvalid)
    }

    /** The task ids of [record] fit [mode]: no PC task in mode B, and never the phone's id for the PC's. */
    private fun ids(
        dir: Path,
        mode: RunMode,
        record: RunRecord,
    ) {
        val pc = record.pcTaskId ?: return
        if (mode == RunMode.B) badFile(dir, "is a mode B run, yet $RUN_RECORD gives a pcTaskId")
        if (pc == record.phoneTaskId) badFile(dir, "gives the PC and the phone the same task id '$pc' in $RUN_RECORD")
    }

    private fun pcLog(
        files: RunFiles,
        dir: Path,
        record: RunRecord,
    ): SessionLog {
        val file = dir.resolve(PC_SESSION).resolve(SessionFiles.LOG_FILE)
        return owned(log(files, file), file, record.pcTaskId, "pcTaskId")
    }

    /** [log], read from [file], once its header names the task [RUN_RECORD] gives as [field]. */
    private fun owned(
        log: SessionLog,
        file: Path,
        expected: TaskId?,
        field: String,
    ): SessionLog {
        val id = expected ?: badFile(file, "is a log, yet $RUN_RECORD gives no $field")
        val logged = log.header.taskId
        if (logged != id) badFile(file, "is the log of task '$logged', not of the $field '$id' in $RUN_RECORD")
        return log
    }

    private fun log(
        files: RunFiles,
        file: Path,
    ): SessionLog =
        try {
            codec.read(files.bytes(file))
        } catch (corrupted: SessionLogException) {
            // A log core cannot read cannot be judged; the run directory is broken, not the run.
            throw HarnessException("$file: ${corrupted.message}", corrupted)
        }
}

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
