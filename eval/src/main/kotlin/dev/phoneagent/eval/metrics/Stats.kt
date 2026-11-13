package dev.phoneagent.eval.metrics

import kotlin.math.sqrt

/** A closed interval of proportions. */
internal data class Interval(
    val low: Double,
    val high: Double,
)

/**
 * The Wilson score interval at 95 % for [successes] out of [n] (design §6.2), `null` when [n] is 0.
 * Its ends are exactly 0 for no successes and 1 for all. Small cells give wide intervals; the
 * summary writes them as they are.
 */
internal fun wilson95(
    successes: Int,
    n: Int,
): Interval? {
    require(successes in 0..n) { "$successes successes out of $n" }
    if (n == 0) return null
    val p = successes.toDouble() / n
    val z2 = Z95 * Z95
    val denominator = 1 + z2 / n
    val center = (p + z2 / (2 * n)) / denominator
    val half = Z95 * sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / denominator
    return Interval(if (successes == 0) 0.0 else center - half, if (successes == n) 1.0 else center + half)
}

/** [part] ÷ [whole], `null` when [whole] is 0. */
internal fun rate(
    part: Int,
    whole: Int,
): Double? = if (whole == 0) null else part.toDouble() / whole

/**
 * A continuous quantity over runs (design §6.2): the median (the mean of the two middle values for
 * an even count), the 90th percentile by nearest rank, the mean, and the sample standard deviation
 * when asked for and there are at least two values.
 */
internal data class Distribution(
    val median: Double,
    val p90: Double,
    val mean: Double,
    val std: Double?,
) {
    companion object {
        /** The distribution of [values], `null` when there are none. */
        fun of(
            values: List<Long>,
            withStd: Boolean,
        ): Distribution? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val size = sorted.size
            val middle = size / 2
            val median = if (size % 2 == 1) sorted[middle].toDouble() else (sorted[middle - 1] + sorted[middle]) / 2.0
            val p90 = sorted[(NINETY * size + PERCENT - 1) / PERCENT - 1].toDouble()
            val doubles = sorted.map(Long::toDouble)
            return Distribution(median, p90, doubles.average(), if (withStd) sampleStd(doubles) else null)
        }
    }
}

/** The sample standard deviation of [values], `null` with fewer than two. */
internal fun sampleStd(values: List<Double>): Double? {
    if (values.size < 2) return null
    val mean = values.average()
    return sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
}

/** The two-sided 95 % quantile of the standard normal distribution. */
private const val Z95 = 1.959963984540054
private const val NINETY = 90
private const val PERCENT = 100
