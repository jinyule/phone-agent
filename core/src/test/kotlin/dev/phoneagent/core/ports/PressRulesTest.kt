package dev.phoneagent.core.ports

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows

class PressRulesTest {
    private val rules = PressRules()

    /** No slop: only the bounds count. */
    private val exact = PressRules(slop = 0)

    /** A button whose center is (50, 425). */
    private val button = Bounds(0, 400, 100, 450)

    private fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long = 300,
    ): UiAction.Swipe = UiAction.Swipe(Target.Point(x1, y1), Target.Point(x2, y2), durationMs)

    private fun PressRules.on(
        swipe: UiAction.Swipe,
        vararg takers: Bounds,
    ): Set<Press> = presses(swipe) { takers.toList() }

    @Test
    fun `the defaults are Android's touch slop and long-press time`() {
        assertEquals(PressRules(slop = 24, longPressMs = 400), rules)
        assertEquals(24, PressRules.DEFAULT_SLOP)
        assertEquals(400, PressRules.DEFAULT_LONG_PRESS_MS)
    }

    @Test
    fun `the slop is a screen distance and the long-press time is positive`() {
        val slops = listOf(-1, 1000).map { assertThrows<IllegalArgumentException>("$it") { PressRules(slop = it) } }
        val times = listOf(0, -1).map { assertThrows<IllegalArgumentException>("$it") { PressRules(longPressMs = it) } }
        assertAll(
            { assertEquals("PressRules.slop must be in 0..999, got -1", slops[0].message) },
            { assertEquals("PressRules.slop must be in 0..999, got 1000", slops[1].message) },
            { assertEquals("PressRules.longPressMs must be > 0, got 0", times[0].message) },
            { assertEquals("PressRules.longPressMs must be > 0, got -1", times[1].message) },
            { assertEquals(0, PressRules(slop = 0).slop) },
            { assertEquals(999, PressRules(slop = 999).slop) },
            { assertEquals(1, PressRules(longPressMs = 1).longPressMs) },
        )
    }

    @Test
    fun `within the slop is at most the slop away on each axis`() {
        val from = Target.Point(500, 500)
        val inside = listOf(Target.Point(524, 476), Target.Point(476, 524), Target.Point(500, 500))
        val outside =
            listOf(Target.Point(525, 500), Target.Point(475, 500), Target.Point(500, 525), Target.Point(500, 475))
        assertAll(
            inside.map { { assertTrue(rules.withinSlop(from, it), "$it") } } +
                outside.map { { assertFalse(rules.withinSlop(from, it), "$it") } },
        )
    }

    @Test
    fun `in pixels the slop is that many thousandths of the display's width across and of its height down`() {
        // 1080 x 2400: 24 thousandths are 25.92 px across and 57.6 px down.
        val px = { dx: Int, dy: Int -> rules.withinSlopInPixels(dx, dy, 1080, 2400) }
        assertAll(
            { assertTrue(px(25, 57), "25, 57") },
            { assertTrue(px(-25, -57), "-25, -57") },
            { assertTrue(px(0, 0), "in place") },
            { assertFalse(px(26, 0), "26 across") },
            { assertFalse(px(-26, 0), "-26 across") },
            { assertFalse(px(0, 58), "58 down") },
            { assertFalse(px(0, -58), "-58 down") },
            // On a 1000 x 1000 display a thousandth is a pixel: exactly the slop is within it.
            { assertTrue(rules.withinSlopInPixels(24, -24, 1000, 1000), "24 of 1000") },
            { assertFalse(rules.withinSlopInPixels(25, 0, 1000, 1000), "25 of 1000 across") },
            { assertFalse(rules.withinSlopInPixels(0, -25, 1000, 1000), "25 of 1000 up") },
        )
    }

    @Test
    fun `in pixels the display size must be positive`() {
        val errors =
            listOf(0 to 2400, 1080 to 0, -1 to 2400).map { (w, h) ->
                assertThrows<IllegalArgumentException>("${w}x$h") { rules.withinSlopInPixels(0, 0, w, h) }.message
            }
        assertEquals(
            listOf(
                "Display size must be positive, got 0x2400",
                "Display size must be positive, got 1080x0",
                "Display size must be positive, got -1x2400",
            ),
            errors,
        )
    }

    @Test
    fun `a quick swipe that stays within the slop is a tap, even with nothing under it`() {
        assertAll(
            { assertEquals(TAP, rules.on(swipe(500, 500, 524, 476))) },
            { assertEquals(TAP, rules.on(swipe(500, 500, 476, 524))) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 525, 500))) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 500, 475))) },
        )
    }

    @Test
    fun `a quick swipe that ends on what it went down on, or within the slop of its edges, is a tap`() {
        val ends =
            mapOf(
                Target.Point(95, 445) to TAP,
                Target.Point(124, 474) to TAP,
                Target.Point(125, 425) to NONE,
                Target.Point(50, 475) to NONE,
                Target.Point(50, 376) to TAP,
                Target.Point(50, 375) to NONE,
            )
        val right = Bounds(200, 400, 300, 450)
        assertAll(
            ends.map { (end, press) ->
                { assertEquals(press, rules.on(swipe(50, 425, end.x, end.y), button), "$end") }
            } +
                listOf(
                    { assertEquals(TAP, rules.on(swipe(250, 425, 176, 425), right), "left edge") },
                    { assertEquals(NONE, rules.on(swipe(250, 425, 175, 425), right), "past the left edge") },
                ),
        )
    }

    @Test
    fun `any of the controls under the start counts`() {
        val wide = Bounds(0, 400, 999, 500)
        assertAll(
            { assertEquals(TAP, rules.on(swipe(50, 425, 900, 425), button, wide)) },
            { assertEquals(NONE, rules.on(swipe(50, 425, 900, 425), button)) },
        )
    }

    @Test
    fun `held for the long-press time it may be a long press as well as a tap, let go before it only a tap`() {
        val later = PressRules(longPressMs = 500)
        assertAll(
            { assertEquals(TAP, rules.on(swipe(50, 425, 50, 425, durationMs = 399))) },
            { assertEquals(BOTH, rules.on(swipe(50, 425, 50, 425, durationMs = 400))) },
            { assertEquals(BOTH, rules.on(swipe(50, 425, 50, 425, durationMs = 5000))) },
            { assertEquals(TAP, later.on(swipe(50, 425, 50, 425, durationMs = 499))) },
            { assertEquals(BOTH, later.on(swipe(50, 425, 50, 425, durationMs = 500))) },
        )
    }

    @Test
    fun `a swipe held for the long-press time may still be a tap where it ends`() {
        assertAll(
            { assertEquals(BOTH, rules.on(swipe(50, 425, 95, 445, durationMs = 5000), button)) },
            { assertEquals(BOTH, rules.on(swipe(50, 425, 124, 474, durationMs = 400), button)) },
            { assertEquals(NONE, rules.on(swipe(50, 425, 125, 425, durationMs = 400), button)) },
        )
    }

    @Test
    fun `each press is judged by its own takers`() {
        val parent = Bounds(0, 400, 300, 450)
        val child = Bounds(0, 400, 60, 450)
        val held = swipe(50, 425, 250, 425, durationMs = 1000)
        val onChild = swipe(50, 425, 400, 425, durationMs = 5000)
        assertAll(
            // At 400 of 1000 ms the touch is at 130: past the child and its slop, still on the parent.
            { assertEquals(TAP, rules.presses(held) { if (it == Press.SHORT) listOf(parent) else listOf(child) }) },
            { assertEquals(HELD, rules.presses(held) { if (it == Press.SHORT) listOf(child) else listOf(parent) }) },
            // At 400 of 5000 ms the touch is at 78, within the slop of the child; it ends past the parent.
            { assertEquals(HELD, rules.presses(onChild) { if (it == Press.SHORT) listOf(parent) else listOf(child) }) },
        )
    }

    @Test
    fun `the takers asked for are those of each press the swipe may make`() {
        val asked = mutableListOf<Press>()
        rules.presses(swipe(50, 425, 50, 900, durationMs = 399)) { press -> listOf<Bounds>().also { asked += press } }
        rules.presses(swipe(50, 425, 50, 900, durationMs = 400)) { press -> listOf<Bounds>().also { asked += press } }
        assertEquals(listOf(Press.SHORT, Press.SHORT, Press.LONG), asked)
    }

    @Test
    fun `a long press is judged where the touch is when the long-press time is up, wherever it ends`() {
        assertAll(
            // 38 of 475 after 400 of 5000 ms: at y = 463, within the slop of the button.
            { assertEquals(HELD, rules.on(swipe(50, 425, 50, 900, durationMs = 5000), button)) },
            // 190 of 475 after 400 of 1000 ms: at y = 615.
            { assertEquals(NONE, rules.on(swipe(50, 425, 50, 900, durationMs = 1000), button)) },
            // 9 of 100 after 400 of 4444 ms: still within the slop of the start.
            { assertEquals(HELD, rules.on(swipe(500, 500, 600, 500, durationMs = 4444))) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 900, 500, durationMs = 400))) },
            // 13.3 of 100 back up after 400 of 3000 ms: 87, rounded toward the start.
            { assertEquals(HELD, exact.on(swipe(500, 100, 500, 0, durationMs = 3000), Bounds(0, 87, 999, 999))) },
            { assertEquals(HELD, exact.on(swipe(500, 0, 500, 100, durationMs = 3000), Bounds(0, 0, 999, 13))) },
            { assertEquals(NONE, exact.on(swipe(500, 0, 500, 100, durationMs = 3000), Bounds(0, 0, 999, 12))) },
        )
    }
}

private val NONE: Set<Press> = emptySet()
private val TAP: Set<Press> = setOf(Press.SHORT)
private val HELD: Set<Press> = setOf(Press.LONG)
private val BOTH: Set<Press> = setOf(Press.SHORT, Press.LONG)
