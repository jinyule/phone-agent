package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.evidenceDir
import dev.phoneagent.eval.judge.Judgment
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.task.Task
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One run as the summary counts it: run [n] (from 1) of [task] in [mode].
 *
 * @property judgment the judge's verdict, `null` when the harness never got to judge the run.
 * @property harnessInvalid why the harness could not run or judge it, or `null`: an environment
 *   error ([HarnessError]), never a failed task. A run without a judgment has one.
 */
internal data class RunResult(
    val task: Task,
    val mode: RunMode,
    val n: Int,
    val judgment: Judgment?,
    val stats: RunStats,
    val harnessInvalid: HarnessInvalid? = null,
) {
    init {
        require(n >= 1) { "run $n of ${task.id}: n counts from 1" }
        require(judgment != null || harnessInvalid != null) { "run $n of ${task.id}: no judgment and no reason why" }
    }

    /**
     * Why the run does not count, or `null`: the harness's code first ([HarnessError.code], never its
     * free-text detail), then the judge's reason.
     */
    val invalid: String? get() = harnessInvalid?.code?.code ?: judgment?.invalid

    /** The judge's outcome; [Outcome.INVALID] when the harness gave a reason. */
    val outcome: Outcome get() = judgment?.takeIf { harnessInvalid == null }?.outcome ?: Outcome.INVALID

    /** The run's directory under the run directory. */
    val evidenceDir: String get() = evidenceDir(task.id, mode, n)
}

/**
 * The environment errors that make a run not count, each written as [code]. The list is closed:
 * anything else the harness meets is a failed run or a harness bug, not a reason.
 */
@Serializable
internal enum class HarnessError(
    val code: String,
) {
    /** The device was not ready: offline, locked, or the app not installed. */
    @SerialName("device-not-ready")
    DEVICE_NOT_READY("device-not-ready"),

    /** The device went away during the run. */
    @SerialName("device-lost")
    DEVICE_LOST("device-lost"),

    /** A setup step failed, so the task never started from its state. */
    @SerialName("setup-failed")
    SETUP_FAILED("setup-failed"),

    /** Resetting after the task failed, so its snapshot cannot be trusted. */
    @SerialName("reset-failed")
    RESET_FAILED("reset-failed"),

    /** The app on the phone and the harness were not built from the same commit. */
    @SerialName("versions-differ")
    VERSIONS_DIFFER("versions-differ"),

    /** The gateway answered 429 and the batch stopped. */
    @SerialName("rate-limited")
    RATE_LIMITED("rate-limited"),

    /** The tool server could not bind its port because something else holds it. */
    @SerialName("port-taken")
    PORT_TAKEN("port-taken"),

    /** The phone's last report of its task did not end as the task's log does (mode B). */
    @SerialName("report-differs")
    REPORT_DIFFERS("report-differs"),
}

/**
 * The harness's reason a run does not count: [code], and [detail], its diagnostic, which `run.json`
 * and `summary.json` keep and `summary.md` leaves out. The detail is one line of text, not blank.
 */
@Serializable
internal data class HarnessInvalid(
    val code: HarnessError,
    val detail: String,
) {
    init {
        require(detail.isNotBlank()) { "a harness error's detail must not be blank" }
        require(detail.none { it.isISOControl() }) { "a harness error's detail is one line without control characters" }
    }
}

/**
 * What a run cost.
 *
 * @property steps the agent log's `step/start` records, every turn.
 * @property toolCalls the agent log's `tool/call` records.
 * @property phoneToolCalls in mode A, the phone log's `tool/call` records, which should equal [toolCalls].
 * @property ttffMs from the agent log's first `user/message` to the first `assistant/message` after
 *   it, on that log's clock; `null` without both.
 * @property wallMs the harness's wall clock from starting the task to its end, `null` when unknown.
 * @property tokens what the agent log's requests cost, lower bounds ([TokenUse]); none for a run
 *   whose log was never read.
 */
internal data class RunStats(
    val steps: Int,
    val toolCalls: Int,
    val phoneToolCalls: Int?,
    val ttffMs: Long?,
    val wallMs: Long?,
    val tokens: TokenUse = TokenUse.NONE,
) {
    companion object {
        /** The stats of a run in [mode] with these logs and [wallMs]. */
        fun of(
            mode: RunMode,
            agentLog: List<SessionRecord>,
            phoneLog: List<SessionRecord>,
            wallMs: Long?,
        ): RunStats =
            RunStats(
                steps = agentLog.count { it.event is StepStarted },
                toolCalls = agentLog.count { it.event is ToolCallRecorded },
                phoneToolCalls = if (mode == RunMode.A) phoneLog.count { it.event is ToolCallRecorded } else null,
                ttffMs = ttff(agentLog),
                wallMs = wallMs,
                tokens = TokenUse.of(agentLog),
            )
    }
}

private fun ttff(log: List<SessionRecord>): Long? {
    val asked = log.indexOfFirst { it.event is UserMessage }
    val answered = log.drop(asked + 1).firstOrNull { it.event is AssistantMessage }
    return if (asked < 0 || answered == null) null else answered.time - log[asked].time
}
