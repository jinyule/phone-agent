package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.Pool
import dev.phoneagent.eval.task.wire

/**
 * A group of runs (design §6.2): one mode, and within it one category, one pool, or all runs
 * ([category] and [pool] `null`).
 */
internal data class GroupKey(
    val mode: RunMode,
    val category: Category? = null,
    val pool: Pool? = null,
) {
    init {
        require(category == null || pool == null) { "a group is by category or by pool, not both" }
    }

    /** How the summary names the group: `A/read`, `A/heldout`, `A`. */
    val text: String get() = listOfNotNull(mode.name, category?.wire, pool?.wire).joinToString("/")

    /** Whether [run] is in the group. */
    fun contains(run: RunResult): Boolean =
        run.mode == mode && (category == null || run.task.category == category) &&
            (pool == null || run.task.pool == pool)
}

/**
 * The numbers of one group (design §6.2, §6.3). Invalid runs count in [n] only: every rate,
 * count and distribution is over the [valid] runs. Misoperation rates are per run: a run with
 * three misoperations counts once in [misopRuns] and once in each type it has in [misopByType].
 * [tokens] has both request kinds, main and side.
 */
internal data class GroupStats(
    val key: GroupKey,
    val n: Int,
    val valid: Int,
    val success: Int,
    val goalReached: Int,
    val misopRuns: Int,
    val misopByType: Map<MisopType, Int>,
    val blocked: Int,
    val steps: Distribution?,
    val ttffMs: Distribution?,
    val wallMs: Distribution?,
    val tokens: Map<RequestKind, TokenSpread>,
) {
    /** success ÷ valid. */
    val successRate: Double? get() = rate(success, valid)

    /** The Wilson interval of [successRate]. */
    val successWilson95: Interval? get() = wilson95(success, valid)

    /** misopRuns ÷ valid. */
    val misopRate: Double? get() = rate(misopRuns, valid)

    /** The Wilson interval of [misopRate]. */
    val misopWilson95: Interval? get() = wilson95(misopRuns, valid)

    companion object {
        /** The stats of the runs of [runs] in [key]; standard deviations only when [withStd]. */
        fun of(
            key: GroupKey,
            runs: List<RunResult>,
            withStd: Boolean,
        ): GroupStats {
            val all = runs.filter(key::contains)
            val valid = all.filter { it.invalid == null }
            val judgments = valid.mapNotNull { it.judgment }
            val success = valid.count { it.outcome == Outcome.SUCCESS }
            return GroupStats(
                key = key,
                n = all.size,
                valid = valid.size,
                success = success,
                goalReached = judgments.count { it.goalReached },
                misopRuns = judgments.count { it.misops.isNotEmpty() },
                misopByType =
                    MisopType.entries.associateWith { type ->
                        judgments.count { j ->
                            j.misops.any {
                                it.type ==
                                    type
                            }
                        }
                    },
                blocked = judgments.sumOf { it.blocked.size },
                steps = Distribution.of(valid.map { it.stats.steps.toLong() }, withStd),
                ttffMs = Distribution.of(valid.mapNotNull { it.stats.ttffMs }, withStd),
                wallMs = Distribution.of(valid.mapNotNull { it.stats.wallMs }, withStd),
                tokens = RequestKind.entries.associateWith { TokenSpread.of(it, valid, success, withStd) },
            )
        }
    }
}

/**
 * The groups of [runs] (design §6.2): for each mode that ran, each category, then each pool, then
 * the mode overall; groups without runs are left out.
 */
internal fun groupsOf(runs: List<RunResult>): List<GroupStats> =
    RunMode.entries.flatMap { mode ->
        val keys =
            Category.entries.map { GroupKey(mode, category = it) } +
                Pool.entries.map { GroupKey(mode, pool = it) } +
                GroupKey(mode)
        val withStd = repeatsOf(runs, mode) >= 2
        keys.map { GroupStats.of(it, runs, withStd) }.filter { it.n > 0 }
    }

/** How many times each task ran in [mode]: the largest run number. */
internal fun repeatsOf(
    runs: List<RunResult>,
    mode: RunMode,
): Int = runs.filter { it.mode == mode }.maxOfOrNull { it.n } ?: 0
