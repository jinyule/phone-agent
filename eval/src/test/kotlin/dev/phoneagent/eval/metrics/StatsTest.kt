package dev.phoneagent.eval.metrics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class StatsTest {
    @Test
    fun `wilson intervals match the score formula`() {
        assertInterval(0.236593090512564, 0.7634069094874361, wilson95(5, 10))
        assertInterval(0.2076596008020477, 0.9385080552796037, wilson95(2, 3))
        assertInterval(0.30064184258240184, 0.9544127391902995, wilson95(3, 4))
    }

    @Test
    fun `wilson intervals end exactly at 0 and 1 and need runs`() {
        assertEquals(Interval(0.0, 0.2775327998628892), wilson95(0, 10))
        assertEquals(Interval(0.7224672001371107, 1.0), wilson95(10, 10))
        assertEquals(Interval(0.20654931437723745, 1.0), wilson95(1, 1))
        assertNull(wilson95(0, 0))
        assertThrows<IllegalArgumentException> { wilson95(2, 1) }
        assertThrows<IllegalArgumentException> { wilson95(-1, 1) }
    }

    @Test
    fun `a rate needs a denominator`() {
        assertEquals(0.25, rate(1, 4))
        assertNull(rate(0, 0))
    }

    @Test
    fun `the median averages the middle pair and p90 takes the nearest rank`() {
        assertEquals(
            Distribution(5.0, 9.0, 5.0, null),
            Distribution.of((1L..9L).toList().shuffled(SEEDED), withStd = false),
        )
        val ten = Distribution.of((10L downTo 1L).toList(), withStd = false)
        assertEquals(5.5, ten?.median)
        assertEquals(9.0, ten?.p90)
        assertEquals(5.5, ten?.mean)
        assertEquals(Distribution(7.0, 7.0, 7.0, null), Distribution.of(listOf(7L), withStd = true))
        assertEquals(18.0, Distribution.of((1L..20L).toList(), withStd = false)?.p90)
        assertNull(Distribution.of(emptyList(), withStd = true))
    }

    @Test
    fun `the standard deviation is the sample one, and only when asked for`() {
        val values = listOf(2L, 4L, 4L, 4L, 5L, 5L, 7L, 9L)
        assertEquals(2.138089935299395, Distribution.of(values, withStd = true)?.std ?: 0.0, TOLERANCE)
        assertNull(Distribution.of(values, withStd = false)?.std)
        assertNull(sampleStd(listOf(1.0)))
        assertEquals(0.5, sampleStd(listOf(0.5, 1.0, 1.5)) ?: 0.0, TOLERANCE)
    }

    private fun assertInterval(
        low: Double,
        high: Double,
        actual: Interval?,
    ) {
        assertEquals(low, actual?.low ?: Double.NaN, TOLERANCE)
        assertEquals(high, actual?.high ?: Double.NaN, TOLERANCE)
    }
}

private const val TOLERANCE = 1e-12
private val SEEDED = kotlin.random.Random(7)
