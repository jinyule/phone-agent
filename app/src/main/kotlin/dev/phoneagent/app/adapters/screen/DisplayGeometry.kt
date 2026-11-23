package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ScreenCoordinates
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface

/**
 * Maps between display pixels and the normalized 0–999 grid (`ScreenCoordinates`): a pixel to its
 * cell as [ScreenPixels.cellOf] does, which the policy judges touches by, and a cell to the one
 * whole pixel a touch there is made at ([toPixel]). Pixel rects are half-open
 * (`right`/`bottom` exclusive, as in [Rect]); normalized [Bounds] are inclusive, so a full-width
 * element spans from 0 to the cell of the last pixel, 999 on an axis of 1000 pixels or more.
 * [touch] says how the display takes touches, for the snapshots read from it: of a display of this
 * size, or `null` when unknown.
 */
internal class DisplayGeometry(
    val width: Int,
    val height: Int,
    val touch: TouchSurface? = null,
) {
    init {
        require(width > 0 && height > 0) { "Display size must be positive, got ${width}x$height" }
        require(touch == null || (touch.widthPx == width && touch.heightPx == height)) {
            "Touch of ${touch?.widthPx}x${touch?.heightPx} for a display of ${width}x$height"
        }
    }

    /** The whole display as a pixel rect. */
    val pixels: Rect get() = Rect(0, 0, width, height)

    /** [rect] clipped to the display and normalized, or `null` when nothing of it is on the display. */
    fun normalize(rect: Rect): Bounds? {
        val clipped = clip(rect) ?: return null
        return Bounds(
            left = ScreenPixels.cellOf(clipped.left, width),
            top = ScreenPixels.cellOf(clipped.top, height),
            right = ScreenPixels.cellOf(clipped.right - 1, width),
            bottom = ScreenPixels.cellOf(clipped.bottom - 1, height),
        )
    }

    /** [rect] intersected with the display, or `null` when empty. */
    fun clip(rect: Rect): Rect? {
        val clipped = Rect(rect)
        return if (clipped.intersect(0, 0, width, height) && !clipped.isEmpty) clipped else null
    }

    /**
     * The one pixel a touch aimed at the normalized cell [point] is made at and checked at, whole
     * on each axis: of the pixels inside the cell (those [normalize] puts in it), the one nearest
     * its middle; with none inside (a display under 1000 pixels across has cells between two
     * pixels), the pixel under its middle. Every touch is made at the pixel this gives, by a
     * gesture and by the helper alike, and what it reaches is checked there ([PointCheck]). It lies
     * in the cells the policy judges the touch by ([ScreenPixels.reach]): the cell itself, or the
     * one of the pixel under the cell's center ([ScreenPixels.aim]).
     */
    fun toPixel(point: Target.Point): PixelPoint =
        PixelPoint(
            x = pixelOf(point.x, width).toFloat(),
            y = pixelOf(point.y, height).toFloat(),
        )

    /** The whole pixel along an axis of [size] pixels that [toPixel] gives the cell [cell]. */
    private fun pixelOf(
        cell: Int,
        size: Int,
    ): Int {
        // The cell holds the pixels p with cell * size <= p * CELLS < (cell + 1) * size.
        val first = ceilDiv(cell.toLong() * size)
        val last = ceilDiv((cell + 1L) * size) - 1
        val middle = (2L * cell + 1) * size / (2L * CELLS)
        return (if (first <= last) middle.coerceIn(first, last) else middle).toInt()
    }

    private fun ceilDiv(scaled: Long): Long = (scaled + CELLS - 1) / CELLS

    private companion object {
        const val CELLS = ScreenCoordinates.MAX + 1
    }
}
