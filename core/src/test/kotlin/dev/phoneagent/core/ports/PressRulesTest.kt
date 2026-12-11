package dev.phoneagent.core.ports

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows

/**
 * Swipes last 288 ms unless a test says otherwise: 18 steps of 16 ms, so the last move before the
 * up is 17/18 of the way, and too short for a long press. By default the long-press time is 400 ms
 * and a move counts against a long press when it is sent before 300 ms.
 */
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
        durationMs: Long = 288,
    ): UiAction.Swipe = UiAction.Swipe(Target.Point(x1, y1), Target.Point(x2, y2), durationMs)

    private fun PressRules.on(
        swipe: UiAction.Swipe,
        vararg takers: Bounds,
        touch: TouchSurface? = null,
        kind: SurfaceKind = SurfaceKind.AGENT,
    ): Set<Press> = presses(swipe, touch, kind) { takers.toList() }

    @Test
    fun `the defaults are Android's touch slop and long-press time, a tenth of a second of margin and a 30 Hz frame`() {
        assertEquals(PressRules(slop = 24, longPressMs = 400, longPressMarginMs = 100, gestureFrameMs = 34), rules)
        assertEquals(24, PressRules.DEFAULT_SLOP)
        assertEquals(400, PressRules.DEFAULT_LONG_PRESS_MS)
        assertEquals(100, PressRules.DEFAULT_LONG_PRESS_MARGIN_MS)
        assertEquals(34, PressRules.DEFAULT_GESTURE_FRAME_MS)
    }

    @Test
    fun `the slop is a screen distance, the long-press time is positive and the margin and the frame are shorter`() {
        val slops = listOf(-1, 1000).map { assertThrows<IllegalArgumentException>("$it") { PressRules(slop = it) } }
        val times = listOf(0, -1).map { assertThrows<IllegalArgumentException>("$it") { PressRules(longPressMs = it) } }
        val margins =
            listOf(-1, 400).map { assertThrows<IllegalArgumentException>("$it") { PressRules(longPressMarginMs = it) } }
        val frames =
            listOf(-1, 300).map { assertThrows<IllegalArgumentException>("$it") { PressRules(gestureFrameMs = it) } }
        assertAll(
            { assertEquals("PressRules.slop must be in 0..999, got -1", slops[0].message) },
            { assertEquals("PressRules.slop must be in 0..999, got 1000", slops[1].message) },
            { assertEquals("PressRules.longPressMs must be > 0, got 0", times[0].message) },
            { assertEquals("PressRules.longPressMs must be > 0, got -1", times[1].message) },
            { assertEquals("PressRules.longPressMarginMs must be in 0..399, got -1", margins[0].message) },
            { assertEquals("PressRules.longPressMarginMs must be in 0..399, got 400", margins[1].message) },
            { assertEquals(0, PressRules(slop = 0).slop) },
            { assertEquals(999, PressRules(slop = 999).slop) },
            { assertEquals(1, PressRules(longPressMs = 1, longPressMarginMs = 0, gestureFrameMs = 0).longPressMs) },
            { assertEquals(0, PressRules(longPressMarginMs = 0).longPressMarginMs) },
            { assertEquals(399, PressRules(longPressMarginMs = 399, gestureFrameMs = 0).longPressMarginMs) },
            { assertEquals("PressRules.gestureFrameMs must be in 0..299, got -1", frames[0].message) },
            { assertEquals("PressRules.gestureFrameMs must be in 0..299, got 300", frames[1].message) },
            { assertEquals(0, PressRules(gestureFrameMs = 0).gestureFrameMs) },
            { assertEquals(299, PressRules(gestureFrameMs = 299).gestureFrameMs) },
            { assertEquals(0, PressRules(longPressMs = 1, longPressMarginMs = 0, gestureFrameMs = 0).gestureFrameMs) },
        )
    }

    @Test
    fun `without a display within the slop is at most the slop away on each axis`() {
        val from = Target.Point(500, 500)
        val inside = listOf(Target.Point(524, 476), Target.Point(476, 524), Target.Point(500, 500))
        val outside =
            listOf(Target.Point(525, 500), Target.Point(475, 500), Target.Point(500, 525), Target.Point(500, 475))
        assertAll(
            inside.map { { assertTrue(rules.withinSlop(from, it, touch = null), "$it") } } +
                outside.map { { assertFalse(rules.withinSlop(from, it, touch = null), "$it") } },
        )
    }

    @Test
    fun `on a display the slop on each axis holds its touch slop and the rounding, and never less than the least`() {
        val from = Target.Point(500, 500)
        val within = {
            touch: TouchSurface,
            dx: Int,
            dy: Int,
            ->
            rules.withinSlop(from, Target.Point(500 + dx, 500 + dy), touch)
        }
        // 1080 x 2400 at 3x: 26 px are 24.07 cells across, so 26; 10.83 down, so 12, less than 24.
        val phone = TouchSurface(1080, 2400, 24, 400)
        // 1039 px across: 25.02 cells, so 27; 1040: exactly 25, so 26.
        val odd = TouchSurface(1039, 2400, 24, 400)
        val even = TouchSurface(1040, 2400, 24, 400)
        // A tiny display with a huge slop: every move is within it.
        val tiny = TouchSurface(64, 64, 1000, 400)
        assertAll(
            { assertTrue(within(phone, 26, 24), "26, 24") },
            { assertTrue(within(phone, -26, -24), "-26, -24") },
            { assertFalse(within(phone, 27, 0), "27 across") },
            { assertFalse(within(phone, -27, 0), "-27 across") },
            { assertFalse(within(phone, 0, 25), "25 down") },
            { assertFalse(within(phone, 0, -25), "25 up") },
            { assertTrue(within(odd, 27, 0), "27 of 1039") },
            { assertFalse(within(odd, 28, 0), "28 of 1039") },
            { assertTrue(within(even, 26, 0), "26 of 1040") },
            { assertFalse(within(even, 27, 0), "27 of 1040") },
            { assertTrue(within(tiny, 499, 499), "tiny") },
            {
                assertTrue(
                    rules.withinSlop(Target.Point(0, 0), Target.Point(999, 999), tiny),
                    "tiny, corner to corner",
                )
            },
            { assertTrue(PressRules(slop = 30).withinSlop(from, Target.Point(530, 530), phone), "the least, 30") },
            { assertFalse(PressRules(slop = 30).withinSlop(from, Target.Point(531, 500), phone), "past the least") },
        )
    }

    @Test
    fun `in pixels the slop is the display's touch slop, or that many thousandths of its size when more`() {
        // 1080 x 2400 at 3x: 24 thousandths are 25.92 px across and 57.6 px down, more than 24 px.
        val phone = TouchSurface(1080, 2400, 24, 400)
        // At 4x the touch slop is 32 px: more than 25.92 across, less than 57.6 down.
        val dense = TouchSurface(1080, 2400, 32, 400)
        val px = { touch: TouchSurface, dx: Int, dy: Int -> rules.withinSlopInPixels(dx, dy, touch) }
        assertAll(
            { assertTrue(px(phone, 25, 57), "25, 57") },
            { assertTrue(px(phone, -25, -57), "-25, -57") },
            { assertTrue(px(phone, 0, 0), "in place") },
            { assertFalse(px(phone, 26, 0), "26 across") },
            { assertFalse(px(phone, -26, 0), "-26 across") },
            { assertFalse(px(phone, 0, 58), "58 down") },
            { assertFalse(px(phone, 0, -58), "-58 down") },
            { assertTrue(px(dense, 32, 57), "32 across at 4x") },
            { assertTrue(px(dense, -32, -57), "-32 across at 4x") },
            { assertFalse(px(dense, 33, 0), "33 across at 4x") },
            { assertFalse(px(dense, 0, 58), "58 down at 4x") },
            // On a 1000 x 1000 display a thousandth is a pixel: exactly the slop is within it.
            { assertTrue(px(TouchSurface(1000, 1000, 0, 400), 24, -24), "24 of 1000") },
            { assertFalse(px(TouchSurface(1000, 1000, 0, 400), 25, 0), "25 of 1000 across") },
            { assertFalse(px(TouchSurface(1000, 1000, 0, 400), 0, -25), "25 of 1000 up") },
            { assertFalse(px(phone, Int.MIN_VALUE, 0), "the most negative move") },
        )
    }

    @Test
    fun `a swipe whose last move stays within the slop is a tap, even with nothing under it`() {
        // The last move is 17/18 of the way: 25 across is 23.6, 26 is 24.6.
        assertAll(
            { assertEquals(TAP, rules.on(swipe(500, 500, 524, 476))) },
            { assertEquals(TAP, rules.on(swipe(500, 500, 475, 525))) },
            { assertEquals(TAP, rules.on(swipe(500, 500, 525, 500))) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 526, 500))) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 500, 474))) },
        )
    }

    @Test
    fun `a swipe whose last move is on what it went down on, or within the slop of its edges, is a tap`() {
        // The button and its slop reach 124 across and 376..474 down; the up is not checked.
        val ends =
            mapOf(
                Target.Point(95, 445) to TAP,
                Target.Point(128, 476) to TAP,
                Target.Point(129, 425) to NONE,
                Target.Point(50, 477) to NONE,
                Target.Point(50, 374) to TAP,
                Target.Point(50, 373) to NONE,
            )
        val right = Bounds(200, 400, 300, 450)
        assertAll(
            ends.map { (end, press) ->
                { assertEquals(press, rules.on(swipe(50, 425, end.x, end.y), button), "$end") }
            } +
                listOf(
                    { assertEquals(TAP, rules.on(swipe(250, 425, 172, 425), right), "left edge") },
                    { assertEquals(NONE, rules.on(swipe(250, 425, 171, 425), right), "past the left edge") },
                ),
        )
    }

    @Test
    fun `a stroke too quick for a move is a tap wherever it ends, one with a move is judged there`() {
        // Under 32 ms a stroke is one step: a down and an up. At 32 ms its one move is half way.
        assertAll(
            { assertEquals(TAP, rules.on(swipe(50, 425, 900, 425, durationMs = 31), button)) },
            { assertEquals(TAP, rules.on(swipe(50, 425, 900, 425, durationMs = 1))) },
            { assertEquals(NONE, rules.on(swipe(50, 425, 900, 425, durationMs = 32), button)) },
            { assertEquals(TAP, rules.on(swipe(50, 425, 198, 425, durationMs = 32), button)) },
            { assertEquals(NONE, rules.on(swipe(50, 425, 200, 425, durationMs = 32), button)) },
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
    fun `held for the long-press time less the margin it may be a long press as well as a tap`() {
        val later = PressRules(longPressMs = 500)
        val noMargin = PressRules(longPressMarginMs = 0)
        assertAll(
            { assertEquals(TAP, rules.on(swipe(50, 425, 50, 425, durationMs = 299))) },
            { assertEquals(BOTH, rules.on(swipe(50, 425, 50, 425, durationMs = 300))) },
            { assertEquals(BOTH, rules.on(swipe(50, 425, 50, 425, durationMs = 5000))) },
            { assertEquals(TAP, later.on(swipe(50, 425, 50, 425, durationMs = 399))) },
            { assertEquals(BOTH, later.on(swipe(50, 425, 50, 425, durationMs = 400))) },
            { assertEquals(TAP, noMargin.on(swipe(50, 425, 50, 425, durationMs = 399))) },
            { assertEquals(BOTH, noMargin.on(swipe(50, 425, 50, 425, durationMs = 400))) },
        )
    }

    @Test
    fun `the long-press time is the display's when it is shorter, never longer than the rules'`() {
        val quicker = TouchSurface(1080, 2400, 24, 300)
        val slower = TouchSurface(1080, 2400, 24, 1500)
        val inPlace = {
            durationMs: Long,
            touch: TouchSurface,
            ->
            rules.on(swipe(50, 425, 50, 425, durationMs), touch = touch)
        }
        assertAll(
            { assertEquals(TAP, inPlace(199, quicker)) },
            { assertEquals(BOTH, inPlace(200, quicker)) },
            { assertEquals(TAP, inPlace(299, slower)) },
            { assertEquals(BOTH, inPlace(300, slower)) },
        )
    }

    @Test
    fun `on the main display a sample the display says is longer than the frame is taken instead`() {
        // 20 steps of 16 ms across a display 1000 px wide with 22 px of touch slop, 25 cells. A long
        // press counts the moves sent before 300 less 100 less the frame: 166 ms with 34, 159 with
        // 41. Going 52 across, move 9 (144 ms) is 23.4 from the start and move 10 (160 ms) 26;
        // going 48, move 10 is 24 and move 11 (176 ms) 26.4.
        val shorter = PressRules(longPressMs = 300)
        val far = swipe(100, 425, 152, 425, durationMs = 320)
        val near = swipe(100, 425, 148, 425, durationMs = 320)
        val main = { swipe: UiAction.Swipe, sampleMs: Int? ->
            shorter.on(swipe, touch = sampled(sampleMs), kind = SurfaceKind.MAIN)
        }
        assertAll(
            { assertEquals(NONE, main(far, null)) },
            { assertEquals(NONE, main(far, 34)) },
            { assertEquals(HELD, main(far, 41)) },
            { assertEquals(NONE, shorter.on(far, touch = sampled(41), kind = SurfaceKind.AGENT)) },
            { assertEquals(HELD, main(near, null)) },
            { assertEquals(HELD, main(near, 16)) },
            { assertEquals(NONE, shorter.on(near, touch = sampled(16), kind = SurfaceKind.AGENT)) },
        )
    }

    @Test
    fun `where the display samples more slowly than a touch long-presses, a long press is judged where it went down`() {
        // 300 less 100 less 200 leaves no time for a move, and so does Int.MAX_VALUE, which a
        // display whose refresh rate reads 0 gives.
        val shorter = PressRules(longPressMs = 300)
        val away = swipe(100, 425, 900, 425, durationMs = 320)
        val quick = swipe(100, 425, 900, 425, durationMs = 16)
        val main = { swipe: UiAction.Swipe, sampleMs: Int ->
            shorter.on(swipe, touch = sampled(sampleMs), kind = SurfaceKind.MAIN)
        }
        assertAll(
            { assertEquals(HELD, main(away, 200)) },
            { assertEquals(HELD, main(away, Int.MAX_VALUE)) },
            { assertEquals(BOTH, main(quick, 200)) },
            { assertEquals(NONE, shorter.on(away, touch = sampled(Int.MAX_VALUE), kind = SurfaceKind.AGENT)) },
        )
    }

    /** A display 1000 px square with 22 px of touch slop that samples a gesture every [sampleMs]. */
    private fun sampled(sampleMs: Int?): TouchSurface = TouchSurface(1000, 1000, 22, 400, gestureSampleMs = sampleMs)

    @Test
    fun `the frame on the main display is the display's sample when longer, else gestureFrameMs`() {
        val custom = PressRules(gestureFrameMs = 20)
        assertEquals(
            listOf(34L, 34L, 34L, 66L, 20L, 33L),
            listOf(
                rules.frameOn(null),
                rules.frameOn(sampled(null)),
                rules.frameOn(sampled(33)),
                rules.frameOn(sampled(66)),
                custom.frameOn(sampled(16)),
                custom.frameOn(sampled(33)),
            ),
        )
    }

    @Test
    fun `a swipe held for the long-press time may still be a tap where its last move is`() {
        assertAll(
            { assertEquals(BOTH, rules.on(swipe(50, 425, 95, 445, durationMs = 5000), button)) },
            // 25 steps: the last move is 24/25 of the way, at (120.1, 471.1); move 18 (at 288 ms) at
            // (102.6, 459.6).
            { assertEquals(BOTH, rules.on(swipe(50, 425, 123, 473, durationMs = 400), button)) },
            // The last move at 155.6, move 18 at 129.2: both past the button's slop.
            { assertEquals(NONE, rules.on(swipe(50, 425, 160, 425, durationMs = 400), button)) },
        )
    }

    @Test
    fun `each press is judged by its own takers`() {
        val parent = Bounds(0, 400, 300, 450)
        val child = Bounds(0, 400, 60, 450)
        val held = swipe(50, 425, 250, 425, durationMs = 1000)
        val onChild = swipe(50, 425, 400, 425, durationMs = 5000)
        assertAll(
            // 62 steps: move 18 (at 290 ms) is at 108, past the child and its slop; the last at 246.8.
            {
                assertEquals(
                    TAP,
                    rules.presses(held, null, SurfaceKind.AGENT) {
                        if (it ==
                            Press.SHORT
                        ) {
                            listOf(parent)
                        } else {
                            listOf(child)
                        }
                    },
                )
            },
            {
                assertEquals(
                    HELD,
                    rules.presses(held, null, SurfaceKind.AGENT) {
                        if (it ==
                            Press.SHORT
                        ) {
                            listOf(child)
                        } else {
                            listOf(parent)
                        }
                    },
                )
            },
            // 312 steps: move 18 (at 288 ms) is at 70.2, on the child; the last at 398.9, past the parent.
            {
                assertEquals(
                    HELD,
                    rules.presses(onChild, null, SurfaceKind.AGENT) {
                        if (it ==
                            Press.SHORT
                        ) {
                            listOf(parent)
                        } else {
                            listOf(child)
                        }
                    },
                )
            },
        )
    }

    @Test
    fun `the takers asked for are those of each press the swipe may make`() {
        val asked = mutableListOf<Press>()
        rules.presses(
            swipe(50, 425, 50, 900, durationMs = 299),
            null,
            SurfaceKind.AGENT,
        ) { press -> listOf<Bounds>().also { asked += press } }
        rules.presses(
            swipe(50, 425, 50, 900, durationMs = 300),
            null,
            SurfaceKind.AGENT,
        ) { press -> listOf<Bounds>().also { asked += press } }
        assertEquals(listOf(Press.SHORT, Press.SHORT, Press.LONG), asked)
    }

    @Test
    fun `a long press is judged at the last move sent before the long-press time less the margin`() {
        val tall = Bounds(0, 400, 100, 540)
        assertAll(
            // 312 steps: move 18 is at 288 ms, y = 452.4, within the slop of the button.
            { assertEquals(HELD, rules.on(swipe(50, 425, 50, 900, durationMs = 5000), button)) },
            // 62 steps: move 18 is at 290 ms, y = 562.9: past the button, within the slop of the tall one.
            { assertEquals(NONE, rules.on(swipe(50, 425, 50, 900, durationMs = 1000), button)) },
            { assertEquals(HELD, rules.on(swipe(50, 425, 50, 900, durationMs = 1000), tall)) },
            // Without the margin, move 24 at 387 ms counts: y = 608.9, past the tall one too.
            {
                assertEquals(
                    NONE,
                    PressRules(longPressMarginMs = 0).on(swipe(50, 425, 50, 900, durationMs = 1000), tall),
                )
            },
            // 277 steps: move 18 is at 288 ms, 8.1 of 125 along: within the slop of the start.
            { assertEquals(HELD, rules.on(swipe(500, 500, 625, 500, durationMs = 4444))) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 900, 500, durationMs = 400))) },
        )
    }

    @Test
    fun `a long press counts the moves sent strictly before then`() {
        // Held 320 ms (420 less 100), 40 steps of 16 ms: move 20 is sent at exactly 320 ms and does
        // not count; move 19 at 472.5 is within the slop of the button, move 20 at 475 past it.
        val rules = PressRules(longPressMs = 420)
        assertEquals(HELD, rules.on(swipe(50, 425, 50, 525, durationMs = 640), button))
    }

    @Test
    fun `with no move sent before then, a long press is judged where the touch went down`() {
        // The display long-presses at 101 ms: less the margin, before the first move at 16 ms.
        val quick = TouchSurface(1080, 2400, 24, 101)
        assertAll(
            { assertEquals(HELD, rules.on(swipe(500, 500, 900, 500), touch = quick)) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 900, 500))) },
            // The first move of this one is 44.4 along, past the slop of 26 across.
            { assertEquals(HELD, rules.on(swipe(100, 500, 900, 500), touch = quick)) },
        )
    }

    @Test
    fun `a move is compared where it is, not rounded to the grid`() {
        // 187 steps: move 18 is at 288 ms, 9.63 of 100 along.
        val down = swipe(500, 0, 500, 100, durationMs = 3000)
        val up = swipe(500, 100, 500, 0, durationMs = 3000)
        assertAll(
            { assertEquals(HELD, exact.on(down, Bounds(0, 0, 999, 10))) },
            { assertEquals(NONE, exact.on(down, Bounds(0, 0, 999, 9))) },
            { assertEquals(HELD, exact.on(up, Bounds(0, 90, 999, 999))) },
            { assertEquals(NONE, exact.on(up, Bounds(0, 91, 999, 999))) },
        )
    }

    @Test
    fun `on a display the presses are judged by its touch slop`() {
        // 1080 x 2400 at 4x: 32 px are 33 cells across. The last move of (100, 425) to (126, 425) is
        // at 124.6: past the button's slop of 24, within its touch slop.
        val dense = TouchSurface(1080, 2400, 32, 400)
        // At 3.375x (320 dp across) 27 px are 28 cells: the last move to 131 is at 126.5.
        val narrow = TouchSurface(1080, 2400, 27, 400)
        assertAll(
            { assertEquals(TAP, rules.on(swipe(100, 425, 126, 425), button, touch = dense)) },
            { assertEquals(NONE, rules.on(swipe(100, 425, 126, 425), button)) },
            { assertEquals(TAP, rules.on(swipe(50, 425, 131, 425), button, touch = narrow)) },
            { assertEquals(NONE, rules.on(swipe(50, 425, 131, 425), button)) },
            // Down, the touch slop is 14 cells, less than 24: the least counts.
            { assertEquals(TAP, rules.on(swipe(50, 425, 50, 476), button, touch = narrow)) },
            { assertEquals(NONE, rules.on(swipe(50, 425, 50, 477), button, touch = narrow)) },
        )
    }

    @Test
    fun `on a display the slop around where it went down is its own on each axis`() {
        // 1080 x 2400 at 4x: 32 px are 33 cells across and 16 down, so 24 down. The last move of a
        // swipe 32 across or 32 down is 30.2 along.
        val dense = TouchSurface(1080, 2400, 32, 400)
        // Turned sideways, across and down change places.
        val sideways = TouchSurface(2400, 1080, 32, 400)
        assertAll(
            { assertEquals(TAP, rules.on(swipe(500, 500, 532, 500), touch = dense)) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 500, 532), touch = dense)) },
            { assertEquals(NONE, rules.on(swipe(500, 500, 532, 500), touch = sideways)) },
            { assertEquals(TAP, rules.on(swipe(500, 500, 500, 532), touch = sideways)) },
        )
    }

    @Test
    fun `a long press is judged by the moves sent, not where a line drawn at the swipe's pace is`() {
        // An item to 300 across: 25 steps, move 18 is at 293 ms and x = 265.6, the last move at
        // 320.8. Drawn as a line, the touch is at 325.5 at 400 ms, past 300 and its slop of 24.
        val item = Bounds(0, 400, 300, 450)
        assertAll(
            { assertEquals(BOTH, rules.on(swipe(100, 425, 330, 425, durationMs = 408), item)) },
            { assertEquals(BOTH, rules.on(swipe(100, 425, 330, 425, durationMs = 408), item, touch = PHONE)) },
        )
    }
}

/** 1080 x 2400 at 3x density, Android's defaults. */
private val PHONE = TouchSurface(1080, 2400, 24, 400)

private val NONE: Set<Press> = emptySet()
private val TAP: Set<Press> = setOf(Press.SHORT)
private val HELD: Set<Press> = setOf(Press.LONG)
private val BOTH: Set<Press> = setOf(Press.SHORT, Press.LONG)
