package dev.phoneagent.core.ports

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * How the 0–999 grid of [ScreenCoordinates] maps to a display's pixels, on one axis of `sizePx`
 * pixels (positive), the same for every port: the one whole pixel a touch at a cell is made at
 * ([aim]), which cell a pixel is in ([cellOf]), and which cells the pixel a touch at a cell goes
 * down on may be in ([reach]), which is what the policy judges a touch at a point by.
 */
public object ScreenPixels {
    /**
     * The one whole pixel a touch at [cell] is made at, by a gesture and by an injection alike:
     * the pixel the cell's center lies in when [cellOf] puts it in the cell, else the pixel of the
     * cell nearest it; with no pixel in the cell (an axis of fewer pixels than cells has cells
     * between two pixels), the pixel the center lies in. It is on the axis, and in [reach].
     */
    public fun aim(
        cell: Int,
        sizePx: Int,
    ): Int {
        // The cell holds the pixels p with cell · size <= p · CELLS < (cell + 1) · size.
        val first = ceilDiv(cell.toLong() * sizePx)
        val last = ceilDiv((cell + 1L) * sizePx) - 1
        val within = (2L * cell + 1) * sizePx / (2L * CELLS)
        return (if (first <= last) within.coerceIn(first, last) else within).toInt()
    }

    /**
     * The cell pixel [px] is in; a pixel before the axis is in its first cell, one past it in its
     * last. A pixel rect's last cell is the one of its last pixel, not of its exclusive end.
     */
    public fun cellOf(
        px: Int,
        sizePx: Int,
    ): Int = (px.toLong() * CELLS / sizePx).toInt().coerceIn(0, ScreenCoordinates.MAX)

    /**
     * The cells the touch at [cell] may go down in: [cell] itself, where [aim] makes it when the
     * cell holds a pixel, and the cell of the pixel the cell's center lies in, where [aim] makes it
     * when the cell holds none. To spare, also the cell of the pixel the center rounds to, where a
     * touch aimed at the center unrounded would go down; a cell more only asks more. The center is
     * kept at the last pixel at most.
     */
    public fun reach(
        cell: Int,
        sizePx: Int,
    ): IntRange {
        val center = ((cell + HALF) * sizePx / CELLS).coerceAtMost(sizePx - 1f)
        val rounded = cellOf(center.toDouble().roundToInt(), sizePx)
        val within = cellOf(floor(center).toInt(), sizePx)
        return minOf(cell, rounded, within)..maxOf(cell, rounded, within)
    }

    /**
     * The cells a touch at the cell ([x], [y]) may go down in on a display that takes touches as
     * [touch] says: [reach] across and down by its size; when [touch] is `null` (the display is not
     * known), [unknownCells] either way of the cell on each axis, within the grid. The policy
     * judges a touch at a point by these cells, and a port finds what may take a touch there by
     * the same ones.
     *
     * @throws IllegalArgumentException when [unknownCells] is negative.
     */
    public fun region(
        x: Int,
        y: Int,
        touch: TouchSurface?,
        unknownCells: Int,
    ): Bounds {
        require(unknownCells >= 0) { "unknownCells must be >= 0, got $unknownCells" }
        val (across, down) =
            if (touch == null) {
                around(x, unknownCells) to around(y, unknownCells)
            } else {
                reach(x, touch.widthPx) to reach(y, touch.heightPx)
            }
        return Bounds(across.first, down.first, across.last, down.last)
    }
}

/** The cells [cells] either way of [cell], within the grid. */
private fun around(
    cell: Int,
    cells: Int,
): IntRange = (cell - cells).coerceAtLeast(0)..(cell + cells).coerceAtMost(ScreenCoordinates.MAX)

/** [scaled] / CELLS, rounded up; [scaled] is not negative. */
private fun ceilDiv(scaled: Long): Long = (scaled + CELLS - 1) / CELLS

/** Cells on an axis. */
private const val CELLS = ScreenCoordinates.MAX + 1

/** From a cell's start to its center. */
private const val HALF = 0.5f
