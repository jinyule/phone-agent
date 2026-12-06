package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface

/**
 * Maps between display pixels and the normalized 0–999 grid (`ScreenCoordinates`): a pixel to its
 * cell as [ScreenPixels.cellOf] does, which the policy judges touches by, and a cell to the one
 * whole pixel a touch there is made at ([toPixel], [ScreenPixels.aim]). Pixel rects are half-open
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
     * on each axis, as [ScreenPixels.aim] gives it: every touch is made at it, by a gesture and by
     * the helper alike, and what it reaches is checked there ([PointCheck]). It lies in the cells
     * the policy judges the touch by ([ScreenPixels.reach]).
     */
    fun toPixel(point: Target.Point): PixelPoint =
        PixelPoint(
            x = ScreenPixels.aim(point.x, width).toFloat(),
            y = ScreenPixels.aim(point.y, height).toFloat(),
        )

    /**
     * The cells a touch aimed at [point] may go down in on this display, by its size, as the
     * policy finds them on a screen that says it ([ScreenPixels.reach] on each axis): the pixel
     * [toPixel] gives is in one of them.
     */
    fun reach(point: Target.Point): Bounds {
        val across = ScreenPixels.reach(point.x, width)
        val down = ScreenPixels.reach(point.y, height)
        return Bounds(across.first, down.first, across.last, down.last)
    }
}
