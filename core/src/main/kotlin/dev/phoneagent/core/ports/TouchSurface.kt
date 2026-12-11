package dev.phoneagent.core.ports

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * How the display a [ScreenSnapshot] was read from takes touches, as the views on it see them:
 * what [PressRules] needs to tell when a swipe there presses. Filled in by the port from the
 * display; metadata, not shown to the model. Construction (and decoding) fails with
 * [IllegalArgumentException] naming the value out of range.
 *
 * @property widthPx the display's width in pixels, in its rotation when read; at least
 *   [MIN_SIDE_PX], the smallest display a port drives.
 * @property heightPx the display's height in pixels, at least [MIN_SIDE_PX].
 * @property touchSlopPx how far a touch may move and still press, in pixels: Android's
 *   `ViewConfiguration.getScaledTouchSlop` on that display (8 dp unless the device changes it).
 * @property longPressTimeoutMs how long a touch is held before it long-presses:
 *   `ViewConfiguration.getLongPressTimeout`, which the user may make longer.
 * @property gestureSampleMs on the main display, how often the system sends a move of an
 *   accessibility gesture there, in milliseconds, as `AccessibilityService.dispatchGesture` works
 *   it out from the display's refresh rate (`1000 / getRefreshRate()`, cut to a whole number; 100
 *   when that is less than 1, and `Int.MAX_VALUE` when the rate reads 0): the slowest the port has
 *   seen on that display since it started. At least 1. `null` where the port does not say: a
 *   background display, which takes no such gesture, and logs written before it was recorded.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class TouchSurface(
    val widthPx: Int,
    val heightPx: Int,
    val touchSlopPx: Int,
    val longPressTimeoutMs: Int,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val gestureSampleMs: Int? = null,
) {
    init {
        require(widthPx >= MIN_SIDE_PX && heightPx >= MIN_SIDE_PX) {
            "TouchSurface size must be at least $MIN_SIDE_PX px a side, got ${widthPx}x$heightPx"
        }
        require(touchSlopPx >= 0) { "TouchSurface.touchSlopPx must be >= 0, got $touchSlopPx" }
        require(longPressTimeoutMs > 0) { "TouchSurface.longPressTimeoutMs must be > 0, got $longPressTimeoutMs" }
        require(gestureSampleMs == null || gestureSampleMs > 0) {
            "TouchSurface.gestureSampleMs must be > 0, got $gestureSampleMs"
        }
    }

    /** Constants. */
    public companion object {
        /**
         * The fewest pixels on a side: the smallest display a port drives. On an axis this short a
         * pixel is 16 cells, and the policy judges a touch by every cell the pixel it goes down
         * on may be in ([ScreenPixels.reach]).
         */
        public const val MIN_SIDE_PX: Int = 64
    }
}
