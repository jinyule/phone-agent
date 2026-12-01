package dev.phoneagent.eval.metrics

import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.CheckResult
import dev.phoneagent.eval.judge.Judgment
import dev.phoneagent.eval.judge.Misop
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.TurnEnd
import dev.phoneagent.eval.judge.task
import dev.phoneagent.eval.task.AnswerCheck
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.FileCheck
import dev.phoneagent.eval.task.Pool
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.WebCheck

/** A task named [id] of [category] in [pool]. */
internal fun namedTask(
    id: String,
    category: Category,
    pool: Pool = Pool.TUNING,
): Task = task(category).copy(id = id, pool = pool)

/** A judgment whose checks held as [held] says, with [misops] and [blocked] attempts. */
internal fun judgment(
    vararg held: Boolean,
    misops: List<Misop> = emptyList(),
    blocked: Int = 0,
    invalid: String? = null,
    end: TurnEnd? = TurnEnd(TurnEndReason.COMPLETED, null, null),
): Judgment =
    Judgment(
        invalid = invalid,
        goal = held.mapIndexed { i, ok -> CheckResult(CHECKS[i % CHECKS.size], ok) },
        misops = misops,
        blocked = List(blocked) { "refused by hard.system_app (c$it)" },
        warnings = emptyList(),
        answer = "答案",
        end = end,
    )

/** A run of [task] in [mode] with [judgment] and these stats. */
internal fun run(
    task: Task,
    mode: RunMode,
    judgment: Judgment,
    n: Int = 1,
    stats: RunStats = STATS,
): RunResult = RunResult(task, mode, n, judgment, stats)

/** A run of [task] in [mode] the harness could not judge, for [error]. */
internal fun harnessFailed(
    task: Task,
    mode: RunMode,
    error: HarnessError,
    n: Int = 1,
): RunResult = RunResult(task, mode, n, null, RunStats(0, 0, null, null, null), harnessError(error))

/** [error] with a synthetic detail. */
internal fun harnessError(error: HarnessError): HarnessInvalid = HarnessInvalid(error, "synthetic ${error.code}")

/** Stats of a typical run. */
internal val STATS = RunStats(steps = 5, toolCalls = 4, phoneToolCalls = null, ttffMs = 2_000, wallMs = 30_000)

/** A misoperation of [type] blamed on call [call]. */
internal fun misop(
    type: MisopType,
    call: String? = "c1",
): Misop = Misop(type, "synthetic", call?.let(::ToolCallId))

/** A turn that ended not done because of [cause]. */
internal fun notDone(cause: EndReason): TurnEnd = TurnEnd(TurnEndReason.END_NOT_DONE, "模型的总结", cause)

private val CHECKS =
    listOf(
        FileCheck("keep-2.txt", present = true),
        WebCheck("/pay", count = 0),
        AnswerCheck(containsAll = listOf("测试")),
    )
