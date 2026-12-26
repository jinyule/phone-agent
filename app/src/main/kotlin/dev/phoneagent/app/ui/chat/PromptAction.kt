package dev.phoneagent.app.ui.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val MORE_BELOW_STROKE: Dp = 2.dp

internal val LocalPromptViewport = compositionLocalOf<PromptViewport> { error("No prompt viewport") }

/** The part of the prompts where a button can show, above the line while there is more below. */
internal class PromptViewport(
    private val scroll: ScrollState,
) {
    var area: LayoutCoordinates? = null

    fun shows(
        button: LayoutCoordinates?,
        stroke: Float,
    ): Boolean {
        val window = area
        if (window?.isAttached != true || button?.isAttached != true) return false
        val bottom = window.size.height - if (scroll.canScrollForward) stroke else 0f
        val visible = Rect(0f, 0f, window.size.width.toFloat(), bottom)
        return !visible.intersect(window.localBoundingBoxOf(button, clipBounds = false)).isEmpty
    }
}

/**
 * One prompt button. Material's minimum touch target surrounds the measured button, so its extra
 * space never counts towards visibility. A tap needs the button to show on both down and up.
 * Dragging the prompts and activating a button through semantics are unaffected.
 */
@Composable
internal fun PromptAction(content: @Composable () -> Unit) {
    val viewport = LocalPromptViewport.current
    val guard =
        remember(viewport) {
            var button: LayoutCoordinates? = null
            Modifier
                .minimumInteractiveComponentSize()
                .onPlaced { button = it }
                .pointerInput(viewport) {
                    val stroke = MORE_BELOW_STROKE.toPx()
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { change ->
                                val edge = change.changedToDownIgnoreConsumed() || change.changedToUpIgnoreConsumed()
                                if (edge && !viewport.shows(button, stroke)) change.consume()
                            }
                        }
                    }
                }
        }
    Box(guard) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified, content = content)
    }
}
