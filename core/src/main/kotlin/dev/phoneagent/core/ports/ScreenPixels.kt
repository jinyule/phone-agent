package dev.phoneagent.core.ports

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * How the 0–999 grid of [ScreenCoordinates] maps to a display's pixels, on one axis of `sizePx`
 * pixels (positive), the same for every port: where a touch at a cell is aimed ([aim]), which cell
 * a pixel is in ([cellOf]), and which cells the pixel a touch at a cell goes down on may be in
 * ([reach]), which is what the policy judges a touch at a point by.
 */
public object ScreenPixels {
    /** The point a touch at [cell] is aimed at, in pixels: the cell's center, not rounded. */
    public fun aim(
        cell: Int,
        sizePx: Int,
    ): Float = (cell + HALF) * sizePx / CELLS

    /**
     * The cell pixel [px] is in; a pixel before the axis is in its first cell, one past it in its
     * last. A pixel rect's last cell is the one of its last pixel, not of its exclusive end.
     */
    public fun cellOf(
        px: Int,
        sizePx: Int,
    ): Int = (px.toLong() * CELLS / sizePx).toInt().coerceIn(0, ScreenCoordinates.MAX)

    /**
     * The cells the touch at [cell] may go down in: [cell] itself, and the cell of the pixel the
     * aim ([aim]) rounds to, where the down is: the helper injects whole pixels, and the system
     * rounds each point of an accessibility gesture to one. To spare, also the cell of the pixel
     * the aim lies in; a cell more only asks more. A port keeps the aim on the display, at the
     * last pixel at most, before rounding it; an aim is never before the first.
     */
    public fun reach(
        cell: Int,
        sizePx: Int,
    ): IntRange {
        val aimed = aim(cell, sizePx).coerceAtMost(sizePx - 1f)
        val rounded = cellOf(aimed.toDouble().roundToInt(), sizePx)
        val within = cellOf(floor(aimed).toInt(), sizePx)
        return minOf(cell, rounded, within)..maxOf(cell, rounded, within)
    }
}

/** Cells on an axis. */
private const val CELLS = ScreenCoordinates.MAX + 1

/** From a cell's start to its center. */
private const val HALF = 0.5f
