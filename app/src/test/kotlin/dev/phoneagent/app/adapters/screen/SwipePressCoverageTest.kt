package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.floor

/**
 * Every press the device may make of a swipe, and every tap, the policy counts too. The touch goes
 * through the production mapping ([DisplayGeometry.toPixel], [HelperInput.pointsOf]) and the
 * element through [DisplayGeometry.normalize]; a touch starts at each cell whose pixel is inside
 * the element, inside its bounds on the grid or not. The device is modelled as an Android view
 * takes a touch: it clicks when every move is within its touch slop of its bounds (right and bottom
 * excluded, as `View.pointInView` checks them), and may long-press when every move sent before the
 * long-press time less the margin is. The moves are the helper's, as on a background display; a
 * tap on the main display goes down in the pixel its point lies in. Every swipe is checked against
 * the press rules ([PressRules.presses]) with the element as what it went down on; a tap, and a
 * swipe from a cell outside the element's bounds (at every third slop, for time), against the
 * policy the app builds, on a screen with the element alone, named "删除": a click of it deletes
 * when it is clickable, a long click when it only takes those, so the policy must find it under
 * the down.
 */
@RunWith(AndroidJUnit4::class)
class SwipePressCoverageTest {
    private val rules = PressRules()
    private val policy = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))

    @Test
    fun everyPressTheDeviceMayMakeOfASwipeThePolicyCountsToo() {
        val misses = Misses()
        val counts = cases().map { it.check(misses) }
        val checked = counts.sumOf { it.first }
        val judged = counts.sumOf { it.second }
        assertTrue("checked $checked swipes", checked > MIN_CHECKED)
        assertTrue("judged $judged swipes from outside the bounds", judged > MIN_JUDGED)
        assertEquals("${misses.count} misses", emptyList<String>(), misses.shown)
    }

    @Test
    fun everyTapThatGoesDownOnTheElementThePolicyJudgesAsATapOnIt() {
        val misses = Misses()
        var outside = 0
        val checked =
            cases().filter { it.touch.touchSlopPx == SLOPS.first() }.sumOf { case ->
                outside += case.startsOutside()
                case.checkTaps(misses)
            }
        assertTrue("checked $checked taps", checked > MIN_TAPS)
        assertTrue("$outside starts outside the bounds", outside > MIN_OUTSIDE_TAPS)
        assertEquals("${misses.count} misses", emptyList<String>(), misses.shown)
    }

    private fun cases(): List<Case> =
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

    /** Touches from inside [rect] along one axis ([across] or down) on a display of [touch]. */
    private inner class Case(
        private val geometry: DisplayGeometry,
        val touch: TouchSurface,
        private val rect: Rect,
        private val across: Boolean,
    ) {
        private val bounds: Bounds = checkNotNull(geometry.normalize(rect))
        private val slopPx = touch.touchSlopPx
        private val cross = if (across) (bounds.top + bounds.bottom) / 2 else (bounds.left + bounds.right) / 2
        private val range = if (across) bounds.left..bounds.right else bounds.top..bounds.bottom

        /** The element, clickable or only long-clickable, on a background or the main display. */
        private fun screen(
            states: Set<ElementState>,
            kind: SurfaceKind,
        ): ScreenSnapshot =
            ScreenSnapshot(
                id = SnapshotId("s1"),
                surface = SurfaceRef(if (kind == SurfaceKind.MAIN) 0 else BACKGROUND, kind),
                pkg = APP,
                activity = null,
                elements =
                    listOf(
                        UiElement(
                            ref = ElementRef("e1"),
                            role = ElementRole.BUTTON,
                            name = "删除",
                            value = null,
                            hint = null,
                            bounds = bounds,
                            states = states,
                            secret = false,
                            parent = null,
                            window = null,
                            resourceId = null,
                        ),
                    ),
                ocr = null,
                quality = TreeQuality.GOOD,
                flags = emptySet(),
                fingerprint = "synthetic",
                touch = touch,
            )

        private val clicked = screen(setOf(ElementState.CLICKABLE), SurfaceKind.AGENT)
        private val held = screen(setOf(ElementState.LONG_CLICKABLE), SurfaceKind.AGENT)
        private val onMain = screen(setOf(ElementState.CLICKABLE), SurfaceKind.MAIN)

        /**
         * Checks the swipes from each start along the axis, each way; adds what the policy misses.
         * The swipes checked, and of them those judged by the policy.
         */
        fun check(misses: Misses): Pair<Int, Int> {
            var checked = 0
            var judged = 0
            for (start in starts()) {
                for (durationMs in DURATIONS) {
                    for (way in listOf(1, -1)) {
                        val (walked, byPolicy) = checkWay(start, durationMs, way, misses)
                        checked += walked
                        judged += byPolicy
                    }
                }
            }
            return checked to judged
        }

        /** Checks a tap at each cell whose pixel is inside [rect], on a background and the main display. */
        fun checkTaps(misses: Misses): Int {
            var checked = 0
            for (along in near()) {
                val point = point(along)
                val downs =
                    listOf(
                        clicked to
                            HelperInput.pointsOf(Stroke(listOf(geometry.toPixel(point)), 0, 1)).let { (xs, ys, _) ->
                                xs[0] to ys[0]
                            },
                        onMain to geometry.toPixel(point).let { floor(it.x).toInt() to floor(it.y).toInt() },
                    )
                for ((screen, down) in downs) {
                    if (!rect.contains(down.first, down.second)) continue
                    checked++
                    val kind = kindOf(tap(point), screen)
                    if (kind !=
                        IntentKind.DELETE
                    ) {
                        misses.add { "$touch $rect $bounds tap $point on ${screen.surface}: $kind" }
                    }
                }
            }
            return checked
        }

        /** How many of the cells whose pixel is inside [rect] are outside [bounds] on the grid. */
        fun startsOutside(): Int = near().count { it !in range && onRect(point(it)) }

        /** The cells near [range] along the axis, either side. */
        private fun near(): IntRange = (range.first - NEAR).coerceAtLeast(0)..(range.last + NEAR).coerceAtMost(MAX)

        /**
         * The first, middle and last cells of [range] whose pixel is inside [rect], and every cell
         * outside it whose pixel is.
         */
        private fun starts(): List<Int> {
            val hit = near().filter { onRect(point(it)) }
            val inside = hit.filter { it in range }
            val middle =
                if (inside.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        inside.first(),
                        inside[inside.size / 2],
                        inside.last(),
                    )
                }
            return (middle + hit.filter { it !in range }).distinct()
        }

        private fun point(along: Int): Target.Point =
            if (across) Target.Point(along, cross) else Target.Point(cross, along)

        private fun onRect(point: Target.Point): Boolean {
            val (xs, ys, _) = HelperInput.pointsOf(Stroke(listOf(geometry.toPixel(point)), 0, 1))
            return rect.contains(xs[0], ys[0])
        }

        /**
         * Swipes from [start] one cell farther each time, until the device makes no press for a
         * while: the swipes checked, and of them those judged by the policy.
         */
        private fun checkWay(
            start: Int,
            durationMs: Long,
            way: Int,
            misses: Misses,
        ): Pair<Int, Int> {
            var checked = 0
            var judged = 0
            var quiet = 0
            var end = start + way
            while (end in 0..MAX && quiet < QUIET_ENDS) {
                val swipe = UiAction.Swipe(point(start), point(end), durationMs)
                val device = devicePresses(swipe)
                val ruled = rules.presses(swipe, touch, SurfaceKind.AGENT) { listOf(bounds) }
                if (!ruled.containsAll(device)) {
                    misses.add { "$touch $rect $bounds $swipe: device $device, rules $ruled" }
                }
                // A swipe within the slop of where it starts is refused, whatever it would press.
                val judgedHere = start !in range && slopPx % JUDGED_SLOP_STEP == 0 && device.isNotEmpty()
                if (judgedHere && !rules.withinSlop(swipe.from, swipe.to, touch)) {
                    judged++
                    val missed =
                        listOfNotNull(clicked.takeIf { Press.SHORT in device }, held.takeIf { Press.LONG in device })
                            .filter { kindOf(swipe(swipe), it) != IntentKind.DELETE }
                    if (missed.isNotEmpty()) {
                        misses.add {
                            "$touch $rect $bounds $swipe: device $device, policy missed it as ${missed.map {
                                it.elements
                                    .single()
                                    .states
                            }}"
                        }
                    }
                }
                quiet = if (device.isEmpty()) quiet + 1 else 0
                checked++
                end += way
            }
            return checked to judged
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

    /** The intent the policy resolves [call] to on [screen]. */
    private fun kindOf(
        call: ToolCall,
        screen: ScreenSnapshot,
    ): IntentKind = policy.resolver.resolve(call, RiskClass.WRITE, screen).kind

    private fun tap(point: Target.Point): ToolCall =
        toolCall(
            "phone_tap",
            "screen" to JsonPrimitive("s1"),
            "x" to JsonPrimitive(point.x),
            "y" to JsonPrimitive(point.y),
        )

    private fun swipe(swipe: UiAction.Swipe): ToolCall =
        toolCall(
            "phone_swipe",
            "x1" to JsonPrimitive(swipe.from.x),
            "y1" to JsonPrimitive(swipe.from.y),
            "x2" to JsonPrimitive(swipe.to.x),
            "y2" to JsonPrimitive(swipe.to.y),
            "durationMs" to JsonPrimitive(swipe.durationMs),
        )

    private fun toolCall(
        name: String,
        vararg args: Pair<String, JsonElement>,
    ): ToolCall =
        ToolCall(
            id = ToolCallId("c1"),
            taskId = TaskId("t1"),
            sessionId = SessionId("s1"),
            name = name,
            args = JsonObject(args.toMap()),
            reason = "a synthetic chat",
        )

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
        const val MIN_TAPS = 10_000
        const val MIN_JUDGED = 100_000
        const val MIN_OUTSIDE_TAPS = 30

        /** Swipes from outside the bounds are judged by the policy at the slops this divides. */
        const val JUDGED_SLOP_STEP = 12
        const val MISSES_SHOWN = 10

        /** Cells either side of an element's bounds a touch may start at and still go down on it. */
        const val NEAR = 8

        /** The background display the helper injects into. */
        const val BACKGROUND = 11
    }
}
