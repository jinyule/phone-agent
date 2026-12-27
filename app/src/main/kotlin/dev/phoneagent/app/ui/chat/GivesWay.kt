package dev.phoneagent.app.ui.chat

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight

/**
 * [vertical] of space above and below the content, given up before the content's least height
 * (its minimum intrinsic height) where there is not height enough for both.
 */
internal fun Modifier.paddingThatGivesWay(vertical: Dp): Modifier = this then PaddingThatGivesWay(vertical)

/**
 * The content is laid out as it is, cut to the height it is given, but asks for no height of its
 * own as its least (its minimum intrinsic height is 0): what shares a row with it says how little
 * the row can do with.
 */
internal fun Modifier.asksNoLeastHeight(): Modifier = this then AsksNoLeastHeight

private data class PaddingThatGivesWay(
    val vertical: Dp,
) : LayoutModifier {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val around = 2 * vertical.roundToPx()
        val most =
            if (constraints.hasBoundedHeight) {
                val least = measurable.minIntrinsicHeight(constraints.maxWidth)
                maxOf(constraints.maxHeight - around, minOf(least, constraints.maxHeight))
            } else {
                Constraints.Infinity
            }
        val content = measurable.measure(constraints.copy(minHeight = 0, maxHeight = most))
        val height = constraints.constrainHeight(content.height + around)
        return layout(content.width, height) { content.placeRelative(0, (height - content.height) / 2) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int = measurable.minIntrinsicHeight(width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int = measurable.maxIntrinsicHeight(width) + 2 * vertical.roundToPx()
}

private data object AsksNoLeastHeight : LayoutModifier {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val content = measurable.measure(constraints)
        return layout(content.width, content.height) { content.placeRelative(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int = 0
}
