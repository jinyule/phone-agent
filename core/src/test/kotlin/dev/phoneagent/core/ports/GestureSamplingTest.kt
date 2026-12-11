package dev.phoneagent.core.ports

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.roundToInt

/**
 * On the main display the system sends the moves of a gesture on a frame clock of its own: at
 * `k · frame` ms after the down, for frames of 8, 11, 16 and 33 ms (120, 90, 60 and 30 Hz), at the
 * point that far along the line, rounded to a pixel. A view there may still long-press when every
 * such move it is sure to have taken by the long-press time, one sent at least the margin before
 * it, is within its touch slop; the policy then counts a long press ([PressRules.presses] on
 * [SurfaceKind.MAIN]). The system samples at the display's refresh rate, with no lower bound; on a
 * display that says how often ([TouchSurface.gestureSampleMs]), every whole number of milliseconds
 * up to 120 and a second, those long presses are counted too. The swipes run across a 1440 x 3200
 * display with a touch slop of 32 px, from an item 60 px from the left edge to one of many right
 * edges.
 */
class GestureSamplingTest {
    @Test
    fun `every long press a gesture sampled at 30 Hz or faster may make on the main display the policy counts`() {
        for (margin in listOf(100, 80, 50)) {
            for (frame in FRAMES) {
                val (held, missed) = sweep(PressRules(longPressMarginMs = margin), frame, SurfaceKind.MAIN)
                assertTrue(held > 0, "frame $frame ms, margin $margin ms: no swipe long-presses")
                assertEquals(emptyList<String>(), missed.take(3), "frame $frame ms, margin $margin ms")
            }
        }
    }

    @Test
    fun `every long press a gesture sampled every n ms may make on the main display is counted when it says n`() {
        val failed =
            SAMPLES.mapNotNull { sampleMs ->
                val surface = SURFACE.copy(gestureSampleMs = sampleMs.toInt())
                val (held, missed) = sweep(PressRules(), sampleMs, SurfaceKind.MAIN, surface)
                "$sampleMs ms: held $held, missed ${missed.take(3)}".takeIf { held == 0 || missed.isNotEmpty() }
            }
        assertEquals(emptyList<String>(), failed)
    }

    @Test
    fun `read as the helper sends them, as on a background display, some of those long presses are missed`() {
        val missed = FRAMES.map { sweep(PressRules(), it, SurfaceKind.AGENT).second.size }
        assertTrue(missed.all { it > 0 }, "missed per frame $missed")
    }

    /** How many swipes may long-press, and those the policy does not count. */
    private fun sweep(
        rules: PressRules,
        frameMs: Long,
        kind: SurfaceKind,
        surface: TouchSurface = SURFACE,
    ): Pair<Int, List<String>> {
        var held = 0
        val missed = ArrayList<String>()
        for (durationMs in DURATIONS) {
            for (right in RIGHTS step 2) {
                val swipe = UiAction.Swipe(Target.Point(FROM, Y), Target.Point(TO, Y), durationMs)
                if (!longPresses(swipe, right, frameMs, rules.longPressMarginMs)) continue
                held++
                val bounds = Bounds(LEFT_PX * CELLS / WIDTH, 406, (right - 1) * CELLS / WIDTH, 440)
                val policy = rules.presses(swipe, surface, kind) { listOf(bounds) }
                if (Press.LONG !in policy) missed += "$durationMs ms to $right px: $policy"
            }
        }
        return held to missed
    }

    /**
     * The view from [LEFT_PX] to [right] may long-press: [swipe] lasts past the long-press time
     * less [marginMs], and every move sent by then is within the slop.
     */
    private fun longPresses(
        swipe: UiAction.Swipe,
        right: Int,
        frameMs: Long,
        marginMs: Int,
    ): Boolean {
        val sure = SURFACE.longPressTimeoutMs - marginMs.toLong()
        val moves = (frameMs until swipe.durationMs step frameMs).filter { it <= sure }
        return swipe.durationMs > sure &&
            moves.all { pixelAt(swipe, it) in LEFT_PX - SURFACE.touchSlopPx until right + SURFACE.touchSlopPx }
    }

    /** Across, the pixel the system's move [timeMs] after the down is at. */
    private fun pixelAt(
        swipe: UiAction.Swipe,
        timeMs: Long,
    ): Int {
        val from = (swipe.from.x + HALF) * WIDTH / CELLS
        val to = (swipe.to.x + HALF) * WIDTH / CELLS
        return (from + (to - from) * (timeMs.toFloat() / swipe.durationMs)).roundToInt()
    }
}

private val FRAMES = listOf(8L, 11L, 16L, 33L)

/** Samples a display may say, in ms: every whole number up to 120, and a second (1 Hz). */
private val SAMPLES = (1L..120L) + 1000L

private val DURATIONS = 250L..520L

private val RIGHTS = 900..1300

private const val WIDTH = 1440

private const val CELLS = 1000

private const val HALF = 0.5f

private const val LEFT_PX = 60

private const val FROM = 50

private const val TO = 960

private const val Y = 425

private val SURFACE = TouchSurface(WIDTH, 3200, 32, 400)
