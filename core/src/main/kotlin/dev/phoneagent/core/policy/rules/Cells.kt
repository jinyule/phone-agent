package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.Bounds
import java.util.BitSet

/**
 * The cells of [region], a bit each, row by row from its top left: which of them an element
 * covers. A region a touch is judged by is at most 33 cells a side ([PolicyTuning.unknownReachCells],
 * [dev.phoneagent.core.ports.ScreenPixels.reach] on the shortest display a snapshot may say), so
 * each element's cells take a bounded number of words.
 */
internal class Cells(
    private val region: Bounds,
) {
    private val width = region.right - region.left + 1
    private val count = width * (region.bottom - region.top + 1)

    /** Every cell of the region. */
    fun all(): BitSet = BitSet(count).apply { set(0, count) }

    /** The cells of the region inside [bounds], or `null` when none is. */
    fun of(bounds: Bounds): BitSet? = if (Geometry.meet(bounds, region)) cover(bounds) else null

    /** The cells of the region inside [bounds], which has a cell in the region ([Geometry.meet]). */
    fun cover(bounds: Bounds): BitSet {
        val left = maxOf(bounds.left, region.left)
        val right = minOf(bounds.right, region.right)
        val top = maxOf(bounds.top, region.top)
        val bottom = minOf(bounds.bottom, region.bottom)
        val inside = BitSet(count)
        var y = top
        do {
            val row = (y - region.top) * width - region.left
            inside.set(row + left, row + right + 1)
            y++
        } while (y <= bottom)
        return inside
    }
}

/** The cells of [cells] that are not in [others]; all of them when [others] is `null`. */
internal fun minus(
    cells: BitSet,
    others: BitSet?,
): BitSet =
    if (others == null) {
        cells
    } else {
        BitSet().apply {
            or(cells)
            andNot(others)
        }
    }

/** The cells in both [a] and [b]. */
internal fun both(
    a: BitSet,
    b: BitSet,
): BitSet =
    BitSet().apply {
        or(a)
        and(b)
    }
