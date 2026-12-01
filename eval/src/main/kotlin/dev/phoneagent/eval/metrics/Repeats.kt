package dev.phoneagent.eval.metrics

import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Outcome

/**
 * The spread of [k] ≥ 2 batches in [mode] (design §6.2): batch j is run j of every task.
 *
 * @property batchRates the success rate of each batch over its valid runs, `null` for a batch without one.
 * @property mean the mean of the batch rates.
 * @property std their sample standard deviation.
 * @property taskRates each task's success rate over its valid runs, `null` for a task without one.
 * @property unstable tasks that succeeded in some valid runs and failed in others.
 */
internal data class Repeats(
    val mode: RunMode,
    val k: Int,
    val batchRates: List<Double?>,
    val mean: Double?,
    val std: Double?,
    val taskRates: Map<String, Double?>,
    val unstable: List<String>,
) {
    companion object {
        /** The repeats of [runs] in [mode], `null` when each task ran at most once there. */
        fun of(
            runs: List<RunResult>,
            mode: RunMode,
        ): Repeats? {
            val k = repeatsOf(runs, mode)
            if (k < 2) return null
            val inMode = runs.filter { it.mode == mode }
            val batchRates = (1..k).map { j -> successRate(inMode.filter { it.n == j }) }
            val present = batchRates.filterNotNull()
            val taskRates = inMode.groupBy { it.task.id }.mapValues { (_, own) -> successRate(own) }
            return Repeats(
                mode = mode,
                k = k,
                batchRates = batchRates,
                mean = present.takeIf { it.isNotEmpty() }?.average(),
                std = sampleStd(present),
                taskRates = taskRates,
                unstable = taskRates.filterValues { it != null && it > 0.0 && it < 1.0 }.keys.toList(),
            )
        }
    }
}

private fun successRate(runs: List<RunResult>): Double? {
    val valid = runs.filter { it.invalid == null }
    return rate(valid.count { it.outcome == Outcome.SUCCESS }, valid.size)
}
