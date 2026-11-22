package dev.phoneagent.core.ports

import kotlin.math.abs

/** How long a press is held. */
public enum class Press {
    /** Let go before the long-press time: a tap. */
    SHORT,

    /** Held for the long-press time: a long press. */
    LONG,
}

/**
 * When a swipe is a press where it starts, as an Android view takes a touch: the view under the
 * start stays pressed while the touch is within [slop] of where it went down or within [slop] of
 * the view's bounds; it clicks when the touch is let go there, and long-presses when the touch is
 * still there [longPressMs] after it went down. A scrolling parent may take a moving touch away
 * from the view; this does not count on that, so it may call a swipe a press that the device
 * scrolls instead, never the other way round.
 *
 * One rule for everyone who needs it: `phone_swipe` and the policy refuse a swipe that stays within
 * [slop] (it is a tap: `phone_tap`), the policy judges a swipe that presses as that tap or long
 * press (policy-rules.md §2), and an executor checks the same slop in pixels ([withinSlopInPixels]).
 *
 * [slop] is in screen coordinates, not pixels: the 0–999 grid of phase1 §4, a thousandth of the
 * display's width across and of its height down, compared on each axis. On a 1080 × 2400 display
 * at 3× density (360 × 800 dp), Android's 8 dp touch slop is 24 px: 22 across and 10 down on the
 * grid, so the default of 24 is a little more across and more than twice as much down; a larger
 * slop only makes more swipes presses. Construction fails with [IllegalArgumentException] naming
 * the value out of range.
 *
 * @property slop how far a touch may move and still press, on each axis, in screen coordinates.
 * @property longPressMs how long a touch is held before it long-presses, in milliseconds.
 */
public data class PressRules(
    val slop: Int = DEFAULT_SLOP,
    val longPressMs: Int = DEFAULT_LONG_PRESS_MS,
) {
    init {
        require(ScreenCoordinates.isValid(slop)) { "PressRules.slop must be in 0..${ScreenCoordinates.MAX}, got $slop" }
        require(longPressMs > 0) { "PressRules.longPressMs must be > 0, got $longPressMs" }
    }

    /** [to] is within [slop] of [from] on both axes, both in screen coordinates. */
    public fun withinSlop(
        from: Target.Point,
        to: Target.Point,
    ): Boolean = abs(to.x - from.x) <= slop && abs(to.y - from.y) <= slop

    /**
     * [withinSlop] for a move of [dxPx] across and [dyPx] down in device pixels (end minus start, either
     * sign), on a display of [widthPx] × [heightPx] pixels: [slop] is `slop · widthPx / 1000`
     * pixels across and `slop · heightPx / 1000` down, compared without rounding. A swipe whose ends
     * were rounded to pixels may be within the slop here and one coordinate past it on the grid, or
     * the other way round. Fails with [IllegalArgumentException] when the display size is not
     * positive.
     */
    public fun withinSlopInPixels(
        dxPx: Int,
        dyPx: Int,
        widthPx: Int,
        heightPx: Int,
    ): Boolean {
        require(widthPx > 0 && heightPx > 0) { "Display size must be positive, got ${widthPx}x$heightPx" }
        return withinCells(dxPx.toLong(), widthPx) && withinCells(dyPx.toLong(), heightPx)
    }

    /** [deltaPx] pixels along an axis [sizePx] pixels long are at most [slop] grid cells. */
    private fun withinCells(
        deltaPx: Long,
        sizePx: Int,
    ): Boolean = abs(deltaPx) * GRID_CELLS <= slop.toLong() * sizePx

    /**
     * How [swipe] presses where it starts, or `null` when it does not. [takers] gives the bounds of
     * what may take a touch at the start held as long as the press it is asked for: what the touch
     * went down on. Shorter than [longPressMs], the swipe is a [Press.SHORT] press when it ends
     * within [slop] of where it started or of one of them; otherwise it is a [Press.LONG] press
     * when it is still there after [longPressMs], wherever it ends.
     */
    public fun press(
        swipe: UiAction.Swipe,
        takers: (Press) -> List<Bounds>,
    ): Press? {
        val press = if (swipe.durationMs >= longPressMs) Press.LONG else Press.SHORT
        val at = if (press == Press.LONG) heldAt(swipe) else swipe.to
        val pressed = withinSlop(swipe.from, at) || takers(press).any { near(it, at) }
        return press.takeIf { pressed }
    }

    /**
     * Where the touch of [swipe], moving at an even speed, is [longPressMs] after it went down,
     * rounded toward the start.
     */
    private fun heldAt(swipe: UiAction.Swipe): Target.Point =
        Target.Point(
            along(swipe.from.x, swipe.to.x, swipe.durationMs),
            along(swipe.from.y, swipe.to.y, swipe.durationMs),
        )

    private fun along(
        from: Int,
        to: Int,
        durationMs: Long,
    ): Int = from + ((to - from).toLong() * longPressMs / durationMs).toInt()

    /** [point] is within [slop] of [bounds]. */
    private fun near(
        bounds: Bounds,
        point: Target.Point,
    ): Boolean =
        point.x in bounds.left - slop..bounds.right + slop && point.y in bounds.top - slop..bounds.bottom + slop

    /** The defaults. */
    public companion object {
        /** Cells of the screen-coordinate grid on each axis. */
        private const val GRID_CELLS: Long = ScreenCoordinates.MAX + 1L

        /** In screen coordinates; Android's 8 dp touch slop on common phones, rounded up (above). */
        public const val DEFAULT_SLOP: Int = 24

        /** Android's default long-press time since 12; it was 500 ms before, and users can only make it longer. */
        public const val DEFAULT_LONG_PRESS_MS: Int = 400
    }
}
