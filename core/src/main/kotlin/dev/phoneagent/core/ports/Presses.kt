package dev.phoneagent.core.ports

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What a press may do where it went down. */
public enum class Press {
    /**
     * The click that letting go may make, however long the touch was held: a control that takes
     * only clicks clicks when let go after a long hold too.
     */
    SHORT,

    /** A long press, made when the touch is held until the long-press time. */
    LONG,
}

/**
 * When a swipe is a press where it starts, as an Android view takes a touch: the view under the
 * start stays pressed while every move of the touch is within the touch slop of its bounds; it
 * clicks when the touch is let go after such moves, wherever the up is (the up is not checked),
 * and long-presses when no move outside has reached it by the long-press time. A swipe is sent as
 * [Strokes] schedules it, so what decides is the moves it sends, not the line it is drawn on.
 *
 * One rule for everyone who needs it: `phone_swipe` and the policy refuse a swipe that stays within
 * the slop (it is a tap: `phone_tap`), the policy judges a swipe that presses as every tap or long
 * press it may be ([presses], policy-rules.md §2), and an executor checks the slop in pixels
 * ([withinSlopInPixels]).
 *
 * The slop is in screen coordinates, not pixels: the 0–999 grid of phase1 §4, a thousandth of the
 * display's width across and of its height down, each axis on its own. Without a [TouchSurface] it
 * is [slop] on both. With one, it is the display's touch slop on each axis, widened for where on
 * the grid a pixel lands, and never less than [slop] ([withinSlop]). The long-press time is the
 * shorter of the display's and [longPressMs], and a move counts against a long press only when it
 * is sent [longPressMarginMs] before that, since a busy view takes moves late; on the main display
 * ([SurfaceKind.MAIN]) [gestureFrameMs] before that again, or the display's
 * [TouchSurface.gestureSampleMs] when that is longer, since the system sends the moves of an
 * accessibility gesture on a clock of its own, up to one of its samples later than these.
 *
 * It may call a swipe a press that the device does not make: a scrolling parent may take a moving
 * touch away from the view, and the touch slop of some views is wider. It leaves out views that
 * set a slop of their own, a view that takes moves more than [longPressMarginMs] late, and touch
 * areas wider than the bounds the screen reports (a tap there has the same gap).
 *
 * Construction fails with [IllegalArgumentException] naming the value out of range.
 *
 * @property slop how far a touch may move and still press, on each axis, in screen coordinates:
 *   all of the slop without a [TouchSurface], the least of it with one.
 * @property longPressMs how long a touch is held before it long-presses, in milliseconds, at most.
 * @property longPressMarginMs how late a view may take a move before the long-press time, in
 *   milliseconds; less than [longPressMs].
 * @property gestureFrameMs how much later than the move read here the system may send one of a
 *   gesture on the main display, in milliseconds, at least: a frame at 30 Hz by default; more when
 *   the display says it samples gestures more slowly ([TouchSurface.gestureSampleMs]). Less than
 *   [longPressMs] less [longPressMarginMs].
 */
public data class PressRules(
    val slop: Int = DEFAULT_SLOP,
    val longPressMs: Int = DEFAULT_LONG_PRESS_MS,
    val longPressMarginMs: Int = DEFAULT_LONG_PRESS_MARGIN_MS,
    val gestureFrameMs: Int = DEFAULT_GESTURE_FRAME_MS,
) {
    init {
        require(ScreenCoordinates.isValid(slop)) { "PressRules.slop must be in 0..${ScreenCoordinates.MAX}, got $slop" }
        require(longPressMs > 0) { "PressRules.longPressMs must be > 0, got $longPressMs" }
        require(longPressMarginMs in 0 until longPressMs) {
            "PressRules.longPressMarginMs must be in 0..${longPressMs - 1}, got $longPressMarginMs"
        }
        require(gestureFrameMs in 0 until longPressMs - longPressMarginMs) {
            "PressRules.gestureFrameMs must be in 0..${longPressMs - longPressMarginMs - 1}, got $gestureFrameMs"
        }
    }

    /**
     * [to] is within the slop of [from] on both axes, both in screen coordinates, on a display that
     * takes touches as [touch] says; `null` when unknown. On each axis of `size` pixels the slop is
     * `ceil(1000 · (touchSlopPx + 2) / size) + 1` cells, at least [slop]: the 2 pixels hold a move
     * rounded to a pixel and a bound between two pixels, the cell where in its cell a point is
     * touched. Without [touch] it is [slop].
     */
    public fun withinSlop(
        from: Target.Point,
        to: Target.Point,
        touch: TouchSurface?,
    ): Boolean {
        val slop = slopOn(touch)
        return abs(to.x - from.x) <= slop.across && abs(to.y - from.y) <= slop.down
    }

    /**
     * Whether a move of [dxPx] across and [dyPx] down in device pixels (end minus start, either
     * sign) on the display of [touch] stays within the slop: on each axis within its touch slop or
     * within [slop] cells (`slop · size / 1000` pixels, compared without rounding), whichever is
     * more. A swipe whose ends were rounded to pixels may be within the slop here and past it on
     * the grid ([withinSlop]), or the other way round.
     */
    public fun withinSlopInPixels(
        dxPx: Int,
        dyPx: Int,
        touch: TouchSurface,
    ): Boolean = withinPixels(dxPx, touch.widthPx, touch) && withinPixels(dyPx, touch.heightPx, touch)

    /** [deltaPx] pixels along an axis [sizePx] pixels long are within the touch slop of [touch] or [slop] cells. */
    private fun withinPixels(
        deltaPx: Int,
        sizePx: Int,
        touch: TouchSurface,
    ): Boolean {
        val moved = abs(deltaPx.toLong())
        return moved <= touch.touchSlopPx || moved * GRID_CELLS <= slop.toLong() * sizePx
    }

    /**
     * Every press [swipe] may make where it starts on a display of [kind] that takes touches as
     * [touch] says (`null` when unknown); empty when it can only be a swipe. [takers] gives the
     * bounds of what may take a touch at the start held as long as the press it is asked for: what
     * the touch went down on. A move counts as pressing when it is within the slop ([withinSlop])
     * of where the touch went down or of one of them.
     * - However long it lasts, the swipe may be a [Press.SHORT] press, when its last move presses:
     *   a device may wait longer before a long press, and a control that takes no long press clicks
     *   when let go however long it was held. With no move (a stroke of one step), it is one.
     * - Lasting at least the long-press time less [longPressMarginMs] (and less [frameOn] on
     *   [SurfaceKind.MAIN]), it may be a [Press.LONG] press too, when its last move sent before then
     *   presses, or no move is sent before then; that is where the touch went down, also when that
     *   time is 0 or less, as on a display that samples gestures more slowly than it long-presses.
     */
    public fun presses(
        swipe: UiAction.Swipe,
        touch: TouchSurface?,
        kind: SurfaceKind,
        takers: (Press) -> List<Bounds>,
    ): Set<Press> {
        val stroke = Moves(swipe, slopOn(touch))
        val frameMs = if (kind == SurfaceKind.MAIN) frameOn(touch) else 0L
        val heldMs = min(touch?.longPressTimeoutMs ?: longPressMs, longPressMs).toLong() - longPressMarginMs - frameMs
        return buildSet {
            if (stroke.presses(stroke.last, takers(Press.SHORT))) add(Press.SHORT)
            if (swipe.durationMs >= heldMs && stroke.presses(stroke.lastBefore(heldMs), takers(Press.LONG))) {
                add(Press.LONG)
            }
        }
    }

    /**
     * How much later than the moves read here the system may send one of a gesture on the main
     * display, a display that takes touches as [touch] says: [gestureFrameMs], or the display's
     * [TouchSurface.gestureSampleMs] when that is longer. Without that (a log written before it was
     * recorded, a test's display) the system is taken to sample at 30 Hz or faster, which it need
     * not: a display reading a lower refresh rate is judged as at 30 Hz. The port checks a swipe on
     * the main display against this before it makes it: the display now sampling more slowly than
     * this, the swipe was judged too late and is not made.
     */
    public fun frameOn(touch: TouchSurface?): Long = max(gestureFrameMs, touch?.gestureSampleMs ?: 0).toLong()

    /** The slop on each axis on a display that takes touches as [touch] says ([withinSlop]). */
    private fun slopOn(touch: TouchSurface?): Slop =
        if (touch == null) {
            Slop(slop, slop)
        } else {
            Slop(cellsOf(touch.touchSlopPx, touch.widthPx), cellsOf(touch.touchSlopPx, touch.heightPx))
        }

    /** The slop in cells on an axis of [sizePx] pixels for a touch slop of [touchSlopPx] pixels ([withinSlop]). */
    private fun cellsOf(
        touchSlopPx: Int,
        sizePx: Int,
    ): Int {
        val cells = ((touchSlopPx + ROUNDING_PX) * GRID_CELLS + sizePx - 1) / sizePx + 1
        return cells.coerceIn(slop.toLong(), ScreenCoordinates.MAX.toLong()).toInt()
    }

    /** The defaults. */
    public companion object {
        /** In screen coordinates; Android's 8 dp touch slop on common phones, rounded up (above). */
        public const val DEFAULT_SLOP: Int = 24

        /** Android's default long-press time since 12; it was 500 ms before, and users can only make it longer. */
        public const val DEFAULT_LONG_PRESS_MS: Int = 400

        /** A view busy for most of a frame or two still takes a move before the long-press time. */
        public const val DEFAULT_LONG_PRESS_MARGIN_MS: Int = 100

        /**
         * A frame at 30 Hz, rounded up. The system samples a gesture at the display's refresh rate,
         * which may be lower; a display says when it is ([TouchSurface.gestureSampleMs]).
         */
        public const val DEFAULT_GESTURE_FRAME_MS: Int = 34
    }
}

/** Cells of the screen-coordinate grid on each axis. */
private const val GRID_CELLS: Long = ScreenCoordinates.MAX + 1L

/** Pixels added to the touch slop: half a pixel each for a move and a bound rounded, and one to spare. */
private const val ROUNDING_PX: Int = 2

/** A slop in screen coordinates, [across] and [down]. */
private class Slop(
    val across: Int,
    val down: Int,
)

/**
 * The moves of [swipe] as [Strokes] sends them, judged against [slop]: move `i` of `steps` lies
 * `i / steps` of the way from the start to the end, compared exactly (no rounding to the grid).
 * Move 0 is the down, where the touch starts.
 */
private class Moves(
    private val swipe: UiAction.Swipe,
    private val slop: Slop,
) {
    private val steps = Strokes.steps(swipe.durationMs, segments = 1)
    private val dx = (swipe.to.x - swipe.from.x).toLong()
    private val dy = (swipe.to.y - swipe.from.y).toLong()

    /** The last move before the up; the down when there is none. */
    val last: Int = steps - 1

    /** The last move sent before [heldMs] after the down; the down when there is none. */
    fun lastBefore(heldMs: Long): Int =
        (steps - 1 downTo 1).firstOrNull { Strokes.timeOf(it, steps, swipe.durationMs) < heldMs } ?: 0

    /** Move [i] is within the slop of the start or of one of [takers]. */
    fun presses(
        i: Int,
        takers: List<Bounds>,
    ): Boolean =
        (abs(dx * i) <= slop.across.toLong() * steps && abs(dy * i) <= slop.down.toLong() * steps) ||
            takers.any { near(it, i) }

    /** Move [i] is within the slop of [bounds]. */
    private fun near(
        bounds: Bounds,
        i: Int,
    ): Boolean {
        val x = swipe.from.x.toLong() * steps + dx * i
        val y = swipe.from.y.toLong() * steps + dy * i
        return x in (bounds.left - slop.across).toLong() * steps..(bounds.right + slop.across).toLong() * steps &&
            y in (bounds.top - slop.down).toLong() * steps..(bounds.bottom + slop.down).toLong() * steps
    }
}
