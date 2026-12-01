package dev.phoneagent.app.adapters.screen

import android.util.Log
import android.view.KeyEvent
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ports.SystemKey
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * [InputInjector] over the helper that owns the agent display ([HelperCore.injectStroke],
 * [HelperCore.injectKey]), the only touch input there (WP14 D2). Only BACK is ever injected as a
 * key: HOME acts on the whole device, not the agent's display, and ENTER is the field's own action.
 *
 * A press in place becomes a down and an up at one pixel; a moving stroke, points [FRAME_MS] apart
 * along its path from the down at 0 to the up at its duration, at least one per segment and at
 * most [MAX_POINTS]. The helper replays them at that pace. A call the helper did not answer counts as
 * not injected: the display went with it, and the port's next call says so.
 */
internal class HelperInput(
    private val helper: HelperCore,
) : InputInjector {
    override suspend fun stroke(
        displayId: Int,
        stroke: Stroke,
    ): Boolean {
        if (stroke.startMs > 0) delay(stroke.startMs)
        val (xs, ys, times) = pointsOf(stroke)
        return answered("injectStroke") { helper.injectStroke(displayId, xs, ys, times) }
    }

    override suspend fun key(
        displayId: Int,
        key: SystemKey,
    ): Boolean =
        when (key) {
            SystemKey.BACK -> answered("injectKey") { helper.injectKey(displayId, KeyEvent.KEYCODE_BACK) }
            SystemKey.HOME, SystemKey.ENTER -> false
        }

    private inline fun answered(
        what: String,
        call: () -> Boolean,
    ): Boolean =
        try {
            call()
        } catch (unanswered: HelperCallException) {
            // The helper is gone or threw; nothing more can be injected through it.
            Log.w(TAG, "$what was not answered", unanswered)
            false
        }

    internal companion object {
        /** Time between two points of a moving stroke, about one frame. */
        const val FRAME_MS = 16L

        /** Most points one stroke may carry (the helper's limit). */
        const val MAX_POINTS = 1_024

        private const val TAG = "PhoneAgentHelperInput"

        /** [stroke]'s points as the helper takes them: x, y and ms after the down, in pixels rounded. */
        fun pointsOf(stroke: Stroke): Triple<IntArray, IntArray, LongArray> {
            val press = stroke.points.size == 1
            val path = if (press) stroke.points + stroke.points else stroke.points
            val segments = path.size - 1
            val steps = if (press) 1 else (stroke.durationMs / FRAME_MS).toInt().coerceIn(segments, MAX_POINTS - 1)
            val xs = IntArray(steps + 1)
            val ys = IntArray(steps + 1)
            val times = LongArray(steps + 1)
            for (i in 0..steps) {
                // Point i lies a fraction i/steps along the path, each segment taking an equal share.
                val along = i.toDouble() * segments / steps
                val segment = along.toInt().coerceAtMost(segments - 1)
                val within = along - segment
                val from = path[segment]
                val to = path[segment + 1]
                xs[i] = (from.x + (to.x - from.x) * within).roundToInt()
                ys[i] = (from.y + (to.y - from.y) * within).roundToInt()
                times[i] = stroke.durationMs * i / steps
            }
            return Triple(xs, ys, times)
        }
    }
}
