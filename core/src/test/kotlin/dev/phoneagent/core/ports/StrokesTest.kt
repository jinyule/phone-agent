package dev.phoneagent.core.ports

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger

class StrokesTest {
    @Test
    fun `a stroke takes a step a frame, at least one a segment and at most the helper's points less one`() {
        assertAll(
            { assertEquals(1, Strokes.steps(1, segments = 1)) },
            { assertEquals(1, Strokes.steps(31, segments = 1)) },
            { assertEquals(2, Strokes.steps(32, segments = 1)) },
            { assertEquals(18, Strokes.steps(300, segments = 1)) },
            { assertEquals(3, Strokes.steps(10, segments = 3)) },
            { assertEquals(1_023, Strokes.steps(60_000, segments = 1)) },
            { assertEquals(1_023, Strokes.steps(Long.MAX_VALUE, segments = 1)) },
            { assertEquals(1_023, Strokes.steps(1, segments = 1_023)) },
        )
    }

    @Test
    fun `a stroke has a segment or more, fewer than the helper's points, and lasts`() {
        val errors =
            listOf(0 to 1L, 1_024 to 1L, 1 to 0L, 1 to -1L).map { (segments, durationMs) ->
                assertThrows<IllegalArgumentException>("$segments, $durationMs") { Strokes.steps(durationMs, segments) }
                    .message
            }
        assertEquals(
            listOf(
                "A moving stroke has 1..1023 segments, got 0",
                "A moving stroke has 1..1023 segments, got 1024",
                "A stroke lasts more than 0 ms, got 0",
                "A stroke lasts more than 0 ms, got -1",
            ),
            errors,
        )
    }

    @Test
    fun `a point is sent its share of the duration after the down, rounded down, for any duration`() {
        val exact = BigInteger.valueOf(Long.MAX_VALUE) * BigInteger.valueOf(1_022) / BigInteger.valueOf(1_023)
        assertAll(
            { assertEquals(0L, Strokes.timeOf(0, 18, 300)) },
            { assertEquals(283L, Strokes.timeOf(17, 18, 300)) },
            { assertEquals(300L, Strokes.timeOf(18, 18, 300)) },
            { assertEquals(293L, Strokes.timeOf(18, 25, 408)) },
            { assertEquals(5L, Strokes.timeOf(1, 2, 10)) },
            { assertEquals(Long.MAX_VALUE, Strokes.timeOf(1_023, 1_023, Long.MAX_VALUE)) },
            { assertEquals(exact.toLong(), Strokes.timeOf(1_022, 1_023, Long.MAX_VALUE)) },
        )
    }

    @Test
    fun `the helper takes a point a frame and at most 1024 points`() {
        assertEquals(16L, Strokes.FRAME_MS)
        assertEquals(1_024, Strokes.MAX_POINTS)
    }
}
