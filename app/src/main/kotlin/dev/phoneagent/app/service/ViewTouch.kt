package dev.phoneagent.app.service

import android.content.Context
import android.util.DisplayMetrics
import android.util.Log
import android.view.ViewConfiguration
import dev.phoneagent.core.ports.TouchSurface

/**
 * What views on a display read about touches, as the system gives it: the touch slop in pixels at
 * the display's density and the long-press time in milliseconds. Either may be one the system does
 * not give (a negative slop, a time that is not positive); [touchSurfaceOf] then estimates it.
 */
internal class ViewTouch(
    val touchSlopPx: Int,
    val longPressTimeoutMs: Int,
)

/**
 * What views read through [context], a context of a display's configuration, which is what
 * [ViewConfiguration.get] asks for.
 */
internal fun viewTouchOf(context: Context): ViewTouch =
    ViewTouch(ViewConfiguration.get(context).scaledTouchSlop, ViewConfiguration.getLongPressTimeout())

/**
 * How display [displayId], [width] x [height] pixels at [densityDpi], takes touches, from what its
 * views read ([read]). A slop the system gives, a device's own included, is used as it is. One it
 * does not give (a negative one) is Android's default, 8 dp, at the display's density, rounded as
 * Android rounds it, at the highest common density (640 dpi) when the density is not one either:
 * the views on that display read the same negative slop, which takes a touch out of them sooner
 * than any slop of zero or more, so the estimate only counts more swipes as presses than they make.
 * A long-press time it does not give is 1 ms, so that any held swipe may be a long press. Each
 * estimate is logged with the display and what was read.
 */
internal fun touchSurfaceOf(
    displayId: Int,
    width: Int,
    height: Int,
    read: ViewTouch,
    densityDpi: Int,
): TouchSurface {
    val slop =
        if (read.touchSlopPx >= 0) {
            read.touchSlopPx
        } else {
            val dpi = if (densityDpi > 0) densityDpi else DisplayMetrics.DENSITY_XXXHIGH
            (TOUCH_SLOP_DP * dpi / DisplayMetrics.DENSITY_DEFAULT.toFloat() + HALF).toInt().also {
                Log.w(
                    TAG,
                    "display $displayId: no touch slop (read ${read.touchSlopPx}); $it px, 8 dp at $dpi dpi " +
                        "(read $densityDpi)",
                )
            }
        }
    val longPress =
        if (read.longPressTimeoutMs > 0) {
            read.longPressTimeoutMs
        } else {
            SHORTEST_LONG_PRESS_MS.also {
                Log.w(
                    TAG,
                    "display $displayId: no long-press time (read ${read.longPressTimeoutMs}); $it ms, the shortest",
                )
            }
        }
    return TouchSurface(width, height, slop, longPress)
}

/** Android's default touch slop, in dp. */
private const val TOUCH_SLOP_DP = 8

/** Rounds a pixel size to the nearest, as `ViewConfiguration` does. */
private const val HALF = 0.5f

/** The long-press time taken when none is given: any held swipe may be a long press. */
private const val SHORTEST_LONG_PRESS_MS = 1

private const val TAG = "ViewTouch"
