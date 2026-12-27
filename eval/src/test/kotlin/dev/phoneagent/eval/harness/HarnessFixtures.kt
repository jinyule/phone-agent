package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.judge.LogBuilder
import dev.phoneagent.eval.judge.log
import dev.phoneagent.eval.metrics.HarnessInvalid
import dev.phoneagent.eval.metrics.Manifest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path

/** The checkout's tasks, device profiles and policy rules, as `evalJudge` passes them. */
internal val TASKS: Path = Path(System.getProperty("phoneagent.eval.tasks"))

/** The checkout's device profiles. */
internal val DEVICES: Path = Path(System.getProperty("phoneagent.eval.devices"))

/** The checkout's policy rules. */
internal val POLICY_RULES: Path = Path(System.getProperty("phoneagent.eval.policyRules"))

/** A task of the checkout's set whose answer is checked against a property (`read-android-version`). */
internal const val READ_TASK = "read-android-version"

/** The property [READ_TASK] asks for. */
internal const val RELEASE = "ro.build.version.release"

/** The manifest of an offline batch on the checkout's profile. */
internal val MANIFEST_SAMPLE =
    Manifest(
        gitCommit = "0123456789abcdef0123456789abcdef01234567",
        dirty = false,
        apkSha256 = null,
        device = "emulator-api36-play",
        buildFingerprint = null,
        model = null,
        protocol = null,
        params = mapOf("repeats" to "1"),
        requests = 0,
    )

/** A task at [level] whose one turn asked, answered [answer] in one step, and ended [end]. */
internal fun answered(
    answer: String,
    end: TurnEndReason = TurnEndReason.COMPLETED,
    level: SecurityLevel = SecurityLevel.STANDARD,
): List<SessionRecord> =
    log {
        start(level)
        add(TurnStarted(1))
        add(UserMessage(UserMessageKind.USER, listOf(Part.Text("问题"))))
        add(StepStarted(1, 1))
        assistant(Part.Text(answer))
        add(StepEnded(1, 1, StepOutcome.COMPLETED))
        turnEnd(end)
    }

/** Writes a run directory and its runs as the harness would. */
internal class RunDirWriter(
    val root: Path,
    manifest: Manifest = MANIFEST_SAMPLE,
) {
    init {
        Files.writeString(root.resolve(MANIFEST), RunJson.manifest(manifest))
    }

    /** The directory of run [n] of [taskId] in [mode], created. */
    fun runDir(
        taskId: String,
        mode: RunMode = RunMode.B,
        n: Int = 1,
    ): Path = Files.createDirectories(root.resolve(taskId).resolve("${mode.name.lowercase()}-$n"))

    /**
     * A run of [taskId] with its [phone] log, `null` for none, and what [run] says of the rest:
     * written as the harness writes [RUN_RECORD], the logs, both snapshots and the web events.
     */
    fun run(
        taskId: String,
        phone: List<SessionRecord>?,
        run: RunSpec = RunSpec(),
    ): Path {
        val dir = runDir(taskId, run.mode, run.n)
        Files.writeString(dir.resolve(RUN_RECORD), RunJson.runRecord(run.record))
        phone?.let { writeLog(dir.resolve(PHONE_SESSION), PHONE_TASK, it) }
        run.pc?.let { writeLog(dir.resolve(PC_SESSION), PC_TASK, it) }
        Files.writeString(dir.resolve(DEVICE_BEFORE), EvidenceJson.snapshot(run.before))
        Files.writeString(dir.resolve(DEVICE_AFTER), EvidenceJson.snapshot(run.after))
        Files.writeString(dir.resolve(WEB_EVENTS), EvidenceJson.webEvents(run.web))
        return dir
    }
}

/**
 * Run [n] in [mode]: the [pc] log in mode A (`null`: none written), the device's state [after] and
 * [before] the task (by default the same), the harness's [record] and the fake server's events [web].
 * The logs' headers name [PHONE_TASK] and [PC_TASK], as the record does by default.
 */
internal data class RunSpec(
    val mode: RunMode = RunMode.B,
    val n: Int = 1,
    val pc: List<SessionRecord>? = null,
    val after: DeviceSnapshot = DeviceSnapshot(properties = mapOf(RELEASE to "16")),
    val record: RunRecord = record(mode, wallMs = 42_000),
    val web: List<WebEvent> = emptyList(),
    val before: DeviceSnapshot = after,
)

/** A [RunRecord] in [mode] naming [PHONE_TASK], and [PC_TASK] in mode A. */
internal fun record(
    mode: RunMode = RunMode.B,
    wallMs: Long? = null,
    harnessInvalid: HarnessInvalid? = null,
): RunRecord = RunRecord(wallMs, harnessInvalid, PHONE_TASK, PC_TASK.takeIf { mode == RunMode.A }, null)

/** The phone's task in the logs [RunDirWriter] writes. */
internal val PHONE_TASK: TaskId = TaskId("t-phone-1")

/** The PC's task in mode A logs [RunDirWriter] writes. */
internal val PC_TASK: TaskId = TaskId("t-pc-1")

/** Writes [records] as the session log in [sessionDir], as core's store would. */
internal fun writeLog(
    sessionDir: Path,
    taskId: TaskId,
    records: List<SessionRecord>,
) {
    val codec = SessionCodec()
    val header =
        SessionHeader(
            version = SessionFormat.CURRENT_VERSION,
            sessionId = SessionId("s-1"),
            taskId = taskId,
            createdAt = 0,
        )
    val text = (listOf(codec.encodeHeader(header)) + records.map(codec::encode)).joinToString("") { "$it\n" }
    Files.createDirectories(sessionDir)
    Files.writeString(sessionDir.resolve(SessionFiles.LOG_FILE), text)
}

/** Copies the tree at [from] to [to], which does not exist yet: the checkout's tasks, to change one. */
internal fun copyTree(
    from: Path,
    to: Path,
) {
    Files.walk(from).use { paths ->
        for (path in paths) Files.copy(path, to.resolve(from.relativize(path).toString()))
    }
}

/** Turn [turn] opened by the user's message, with one step holding [step]; the turn is left open. */
internal fun LogBuilder.turn(
    turn: Int,
    step: LogBuilder.() -> Unit,
) {
    add(TurnStarted(turn))
    add(UserMessage(UserMessageKind.USER, listOf(Part.Text("问题"))))
    add(StepStarted(turn, 1))
    step()
    add(StepEnded(turn, 1, StepOutcome.COMPLETED))
}
