package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every press the device may make of a swipe, the policy's rules ([PressRules.presses]) count too.
 * The swipe goes through the production mapping ([DisplayGeometry.toPixel], [HelperInput.pointsOf])
 * and the element through [DisplayGeometry.normalize]; the device is modelled as an Android view
 * takes a touch: it clicks when every move is within its touch slop of its bounds (right and bottom
 * excluded, as `View.pointInView` checks them), and may long-press when every move sent before the
 * long-press time less the margin is. The moves are the helper's, as on a background display.
 */
@RunWith(AndroidJUnit4::class)
class SwipePressCoverageTest {
    private val rules = PressRules()

    @Test
    fun everyPressTheDeviceMayMakeOfASwipeThePolicyCountsToo() {
        val cases =
            WIDTHS.flatMap { width ->
                val height = width * 20 / 9
                val geometry = DisplayGeometry(width, height)
                SLOPS.flatMap { slopPx ->
                    val touch = TouchSurface(width, height, slopPx, LONG_PRESS_MS)
                    listOf(true, false).flatMap { across ->
                        val (size, crossSize) = if (across) width to height else height to width
                        rectsOn(size, crossSize, across).map { Case(geometry, touch, it, across) }
                    }
                }
            }
        val misses = Misses()
        val checked = cases.sumOf { it.check(misses) }
        assertTrue("checked $checked swipes", checked > MIN_CHECKED)
        assertEquals("${misses.count} misses", emptyList<String>(), misses.shown)
    }

    /** Swipes from inside [rect] along one axis ([across] or down) on a display of [touch]. */
    private inner class Case(
        private val geometry: DisplayGeometry,
        private val touch: TouchSurface,
        private val rect: Rect,
        private val across: Boolean,
    ) {
        private val bounds: Bounds = checkNotNull(geometry.normalize(rect))
        private val slopPx = touch.touchSlopPx

        /** Checks the swipes from each start along the axis, each way; adds what the policy misses. */
        fun check(misses: Misses): Int {
            var checked = 0
            val cross = if (across) (bounds.top + bounds.bottom) / 2 else (bounds.left + bounds.right) / 2
            for (start in startsOf(if (across) bounds.left..bounds.right else bounds.top..bounds.bottom, cross)) {
                for (durationMs in DURATIONS) {
                    for (way in listOf(1, -1)) checked += checkWay(start, cross, durationMs, way, misses)
                }
            }
            return checked
        }

        /** The first, middle and last grid coordinates of [range] whose pixel is inside [rect]. */
        private fun startsOf(
            range: IntRange,
            cross: Int,
        ): List<Int> {
            val inside = range.filter { onRect(point(it, cross)) }
            return if (inside.isEmpty()) emptyList() else listOf(inside.first(), inside[inside.size / 2], inside.last())
        }

        private fun point(
            along: Int,
            cross: Int,
        ): Target.Point = if (across) Target.Point(along, cross) else Target.Point(cross, along)

        private fun onRect(point: Target.Point): Boolean {
            val (xs, ys, _) = HelperInput.pointsOf(Stroke(listOf(geometry.toPixel(point)), 0, 1))
            return rect.contains(xs[0], ys[0])
        }

        /** Swipes from [start] one cell farther each time, until the device makes no press for a while. */
        private fun checkWay(
            start: Int,
            cross: Int,
            durationMs: Long,
            way: Int,
            misses: Misses,
        ): Int {
            var checked = 0
            var quiet = 0
            var end = start + way
            while (end in 0..MAX && quiet < QUIET_ENDS) {
                val swipe = UiAction.Swipe(point(start, cross), point(end, cross), durationMs)
                val device = devicePresses(swipe)
                val policy = rules.presses(swipe, touch, SurfaceKind.AGENT) { listOf(bounds) }
                if (!policy.containsAll(device)) {
                    misses.add { "$touch $rect $bounds $swipe: device $device, policy $policy" }
                }
                quiet = if (device.isEmpty()) quiet + 1 else 0
                checked++
                end += way
            }
            return checked
        }

        private fun devicePresses(swipe: UiAction.Swipe): Set<Press> {
            val stroke = Stroke(listOf(geometry.toPixel(swipe.from), geometry.toPixel(swipe.to)), 0, swipe.durationMs)
            val (xs, ys, times) = HelperInput.pointsOf(stroke)
            val moves = 1 until xs.size - 1
            val inSlop = { i: Int ->
                xs[i] >= rect.left - slopPx && xs[i] < rect.right + slopPx &&
                    ys[i] >= rect.top - slopPx && ys[i] < rect.bottom + slopPx
            }
            val heldMs = LONG_PRESS_MS - PressRules.DEFAULT_LONG_PRESS_MARGIN_MS
            return buildSet {
                if (moves.all(inSlop)) add(Press.SHORT)
                if (swipe.durationMs >= heldMs && moves.filter { times[it] < heldMs }.all(inSlop)) add(Press.LONG)
            }
        }
    }

    /** How many swipes the policy misses, and the first few. */
    private class Misses {
        var count = 0
        val shown = ArrayList<String>()

        fun add(miss: () -> String) {
            if (count++ < MISSES_SHOWN) shown += miss()
        }
    }

    /**
     * Element rects along an axis of [size] pixels, [crossSize] the other way: thin to wide, near
     * the start and in the middle.
     */
    private fun rectsOn(
        size: Int,
        crossSize: Int,
        across: Boolean,
    ): List<Rect> =
        listOf(1, 3, size / 37, size / 10, size / 3).filter { it > 0 }.flatMap { length ->
            listOf(size / 7, size / 2 - length / 2).map { from ->
                val crossFrom = crossSize / 4
                val crossTo = crossSize * 3 / 4
                if (across) {
                    Rect(from, crossFrom, from + length, crossTo)
                } else {
                    Rect(
                        crossFrom,
                        from,
                        crossTo,
                        from + length,
                    )
                }
            }
        }

    private companion object {
        /** Display widths in pixels, from the agent display's smallest common ones to large phones. */
        val WIDTHS = listOf(320, 360, 480, 540, 720, 1080, 1220, 1440, 1600)

        /** Touch slops in pixels, wider than any density gives at those widths. */
        val SLOPS = (0..48 step 4).toList()

        /** No move, one move, under and over the long-press time less the margin, long. */
        val DURATIONS = listOf(20L, 40L, 288L, 300L, 408L, 1000L)

        const val LONG_PRESS_MS = 400
        const val MAX = 999

        /** Ends past the last press before the walk out stops. */
        const val QUIET_ENDS = 3
        const val MIN_CHECKED = 100_000
        const val MISSES_SHOWN = 10
    }
}
