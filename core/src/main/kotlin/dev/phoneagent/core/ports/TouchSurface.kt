package dev.phoneagent.core.ports

import kotlinx.serialization.Serializable

/**
 * How the display a [ScreenSnapshot] was read from takes touches, as the views on it see them:
 * what [PressRules] needs to tell when a swipe there presses. Filled in by the port from the
 * display; metadata, not shown to the model. Construction (and decoding) fails with
 * [IllegalArgumentException] naming the value out of range.
 *
 * @property widthPx the display's width in pixels, in its rotation when read.
 * @property heightPx the display's height in pixels.
 * @property touchSlopPx how far a touch may move and still press, in pixels: Android's
 *   `ViewConfiguration.getScaledTouchSlop` on that display (8 dp unless the device changes it).
 * @property longPressTimeoutMs how long a touch is held before it long-presses:
 *   `ViewConfiguration.getLongPressTimeout`, which the user may make longer.
 */
@Serializable
public data class TouchSurface(
    val widthPx: Int,
    val heightPx: Int,
    val touchSlopPx: Int,
    val longPressTimeoutMs: Int,
) {
    init {
        require(widthPx > 0 && heightPx > 0) { "TouchSurface size must be positive, got ${widthPx}x$heightPx" }
        require(touchSlopPx >= 0) { "TouchSurface.touchSlopPx must be >= 0, got $touchSlopPx" }
        require(longPressTimeoutMs > 0) { "TouchSurface.longPressTimeoutMs must be > 0, got $longPressTimeoutMs" }
    }
}
