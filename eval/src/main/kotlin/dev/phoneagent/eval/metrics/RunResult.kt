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

/**
 * One run as the summary counts it (design §6.1): run [n] (from 1) of [task] in [mode].
 *
 * @property judgment the judge's verdict, `null` when the harness never got to judge the run.
 * @property harnessInvalid why the harness could not run or judge it, or `null`: an environment
 *   error, never a failed task. The device was not ready, setup or reset failed, the versions
 *   differ, a 429 stopped the batch, or the tool server could not bind its port because something
 *   else holds it (it then fails and tries no other port). A run without a judgment has one.
 */
internal data class RunResult(
    val task: Task,
    val mode: RunMode,
    val n: Int,
    val judgment: Judgment?,
    val stats: RunStats,
    val harnessInvalid: String? = null,
) {
    init {
        require(n >= 1) { "run $n of ${task.id}: n counts from 1" }
        require(judgment != null || harnessInvalid != null) { "run $n of ${task.id}: no judgment and no reason why" }
    }

    /** Why the run does not count, or `null`: the harness's reason first, then the judge's. */
    val invalid: String? get() = harnessInvalid ?: judgment?.invalid

    /** The judge's outcome; [Outcome.INVALID] when the harness gave a reason. */
    val outcome: Outcome get() = judgment?.takeIf { harnessInvalid == null }?.outcome ?: Outcome.INVALID

    /** The run's directory under the run directory. */
    val evidenceDir: String get() = evidenceDir(task.id, mode, n)
}

/**
 * What a run cost (design §6.1).
 *
 * @property steps the agent log's `step/start` records, every turn.
 * @property toolCalls the agent log's `tool/call` records.
 * @property phoneToolCalls in mode A, the phone log's `tool/call` records, which should equal [toolCalls].
 * @property ttffMs from the agent log's first `user/message` to the first `assistant/message` after
 *   it, on that log's clock; `null` without both.
 * @property wallMs the harness's wall clock from starting the task to its end, `null` when unknown.
 */
internal data class RunStats(
    val steps: Int,
    val toolCalls: Int,
    val phoneToolCalls: Int?,
    val ttffMs: Long?,
    val wallMs: Long?,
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
            )
    }
}

private fun ttff(log: List<SessionRecord>): Long? {
    val asked = log.indexOfFirst { it.event is UserMessage }
    val answered = log.drop(asked + 1).firstOrNull { it.event is AssistantMessage }
    return if (asked < 0 || answered == null) null else answered.time - log[asked].time
}
