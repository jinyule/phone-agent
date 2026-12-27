package dev.phoneagent.app.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Drops every touch that went down while [disarmed] said so, to its end: the element under it sees
 * it consumed, so it is no tap even if the element was enabled meanwhile.
 */
internal fun Modifier.dropTouchesBegunWhile(disarmed: () -> Boolean): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (disarmed()) {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }

/**
 * Keeps a touch that goes down outside of this element's bounds from being a tap on anything in it.
 * A touch near an element lower than a touch target counts as on it, and so on what is in it where
 * the touch is, also on what it does not show there, being scrolled. The touch going down is
 * consumed, which a tap needs unconsumed; a drag from there still scrolls the element. What is
 * done without a touch, as a screen reader does it, is not affected.
 */
internal fun Modifier.dropTapsBegunOutside(): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { change ->
                    val (x, y) = change.position
                    val inside = x >= 0f && x < size.width && y >= 0f && y < size.height
                    if (change.changedToDownIgnoreConsumed() && !inside) change.consume()
                }
            }
        }
    }
