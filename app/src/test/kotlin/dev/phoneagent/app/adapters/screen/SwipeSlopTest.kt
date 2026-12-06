package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.testing.AppGolden
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The executor judges a swipe again on the display's pixels, by the press rules the policy judges
 * it by ([PressRules.withinSlopInPixels]): kept on the display and rounded to the whole pixels the
 * touch goes down and up on, a swipe that ends where it starts or within the touch slop of it is a
 * tap or a long press there, and is not made, by a gesture or by the helper, whatever it lasts. Nor
 * is a swipe on a display that takes touches otherwise than on the screen the policy judged it on
 * (MOVED). The reasons the model reads are in `main-display/swipe-checks.expected.txt`.
 */
@RunWith(AndroidJUnit4::class)
class SwipeSlopTest {
    private val host = FakeHost()

    /** Strokes the helper was asked to make. */
    private val injected = ArrayList<Stroke>()

    private val injector =
        object : InputInjector {
            override suspend fun stroke(
                displayId: Int,
                stroke: Stroke,
            ): Boolean = injected.add(stroke)

            override suspend fun key(
                displayId: Int,
                key: SystemKey,
            ): Boolean = false
        }

    /** What a swipe came to: its result, the gestures asked of the system and the strokes of the helper. */
    private data class Swiped(
        val result: Actuator.Result,
        val gestures: Int,
        val injected: Int,
    )

    /** The press rules the swipes are judged by. */
    private var rules = PressRules()

    /**
     * Swipes from [from] to [to] in [durationMs] on a 1000×2000 display that takes touches as
     * [touch] says, under [rules], with the helper on hand, on the main display or the background
     * one ([kind]); the system refuses gestures on neither.
     */
    private suspend fun swipe(
        from: PixelPoint,
        to: PixelPoint,
        touch: TouchSurface? = TouchSurface(1000, 2000, 60, 400),
        durationMs: Long = 300,
        kind: SurfaceKind = SurfaceKind.MAIN,
    ): Swiped {
        host.gestures.clear()
        injected.clear()
        val geometry = DisplayGeometry(1000, 2000, touch)
        val actuator = Actuator(host, SurfaceRef(0, kind), geometry, ScreenTimings(), injector) { false }
        val result = actuator.swipe(from, to, durationMs, rules = rules)
        return Swiped(result, host.gestures.size, injected.size)
    }

    private fun notMade(): Swiped = Swiped(Actuator.Result.NotDone(inSlop()), 0, 0)

    private val made = Swiped(Actuator.Result.Done(Actuator.Via.GESTURE), 1, 0)

    /** The reason a swipe within the slop gives, as the golden has it. */
    private fun inSlop(): String =
        "on the display this swipe ends within the touch slop of where it starts, which makes it a " +
            "tap or a long press there, so it was not made; use phone_tap for those"

    @Test
    fun aSwipeWhoseEndsAreKeptOnTheSamePixelIsNotMade() =
        runTest {
            val seen = SurfaceKind.entries.map { swipe(PixelPoint(1200f, 500f), PixelPoint(1500f, 500f), kind = it) }

            assertEquals(listOf(notMade(), notMade()), seen)
        }

    @Test
    fun aSwipeWhoseEndsRoundToTheSamePixelIsNotMade() =
        runTest {
            // No slop at all: only rounding makes the two ends one pixel.
            val bare = TouchSurface(1000, 2000, 0, 400)
            rules = PressRules(slop = 0)
            val seen =
                listOf(
                    swipe(PixelPoint(500.4f, 500f), PixelPoint(499.6f, 500f), bare),
                    swipe(PixelPoint(500.4f, 500f), PixelPoint(500.6f, 500f), bare),
                )

            // 500.4 and 500.6 go down and up on 500 and 501: a move of a pixel.
            assertEquals(listOf(notMade(), made), seen)
        }

    @Test
    fun aSwipeMovingWithinTheTouchSlopIsNotMade() =
        runTest {
            val seen =
                listOf(
                    swipe(PixelPoint(500f, 500f), PixelPoint(560f, 500f)),
                    swipe(PixelPoint(500f, 500f), PixelPoint(500f, 440f)),
                    swipe(PixelPoint(500f, 500f), PixelPoint(561f, 500f)),
                    swipe(PixelPoint(500f, 500f), PixelPoint(500f, 439f)),
                )

            // The display's slop, 60 pixels, is more than the rules' 24 cells on either axis.

            assertEquals(listOf(notMade(), notMade(), made, made), seen)
        }

    @Test
    fun aLongSwipeMovingWithinTheTouchSlopIsNotMadeEither() =
        runTest {
            val seen = swipe(PixelPoint(500f, 500f), PixelPoint(530f, 520f), durationMs = 2_000)

            assertEquals(notMade(), seen)
        }

    @Test
    fun aSwipeKeptOnTheDisplayWithinTheTouchSlopIsNotMade() =
        runTest {
            // Its end is kept at 999, 9 pixels from its start; unkept, it would move 410.
            val seen =
                SurfaceKind.entries.map {
                    swipe(PixelPoint(990f, 500f), PixelPoint(1400f, 500f), TouchSurface(1000, 2000, 8, 400), kind = it)
                }

            assertEquals(listOf(notMade(), notMade()), seen)
        }

    @Test
    fun withoutTheDisplaysSlopTheSlopOfTheRulesCounts() =
        runTest {
            // 24 cells across 1000 pixels: 24 pixels.
            val seen =
                listOf(
                    swipe(PixelPoint(500f, 500f), PixelPoint(524f, 500f), touch = null),
                    swipe(PixelPoint(500f, 500f), PixelPoint(525f, 500f), touch = null),
                )

            assertEquals(listOf(notMade(), made), seen)
        }

    @Test
    fun onADisplayTooSmallToSayATouchSlopOnlyTheEndsCount() =
        runTest {
            val seen =
                listOf(63, 64).flatMap { width ->
                    val main = SurfaceRef(0, SurfaceKind.MAIN)
                    val actuator = Actuator(host, main, DisplayGeometry(width, 1600), ScreenTimings(), null) { false }
                    listOf(PixelPoint(10.4f, 300f), PixelPoint(11f, 300f)).map { up ->
                        host.gestures.clear()
                        actuator.swipe(PixelPoint(10.2f, 300f), up, 300, rules = rules) to host.gestures.size
                    }
                }

            // 63 pixels across: a move of a pixel is made. 64 pixels: the rules' 24 cells are 1.5
            // pixels, and a move of one is within them.
            val notDone = Actuator.Result.NotDone(inSlop()) to 0
            assertEquals(listOf(notDone, Actuator.Result.Done(Actuator.Via.GESTURE) to 1, notDone, notDone), seen)
        }

    /** The display as the port reads it, taking touches as [current] says. */
    private var current: TouchSurface? = TouchSurface(GEOMETRY.width, GEOMETRY.height, 21, 500)

    private val reading: ScreenHost =
        object : ScreenHost by host {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface? = current
        }

    private fun TestScope.port() =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { reading },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
        )

    /** A swipe judged on a screen read while the display took touches as [then], made once they are as [now]. */
    private suspend fun TestScope.judgedThenMade(
        then: TouchSurface,
        now: TouchSurface?,
    ): Pair<ActionOutcome.Status, Int> {
        host.gestures.clear()
        current = then
        host.show(button("OK", Rect(0, 1000, 500, 1100)))
        val port = port()
        val judged = port.snapshot(SnapshotOptions())
        current = now
        val swipe = UiAction.Swipe(Target.Point(750, 300), Target.Point(750, 700), 300)
        val outcome = port.act(swipe, on = null, judged = judged.id)
        return outcome.status to host.gestures.size
    }

    @Test
    fun aSwipeIsNotMadeOnceTheDisplayTakesTouchesOtherwiseThanWhenItWasJudged() =
        runTest {
            val then = TouchSurface(GEOMETRY.width, GEOMETRY.height, 21, 500)
            val seen =
                listOf(
                    then,
                    then.copy(touchSlopPx = 22),
                    then.copy(longPressTimeoutMs = 499),
                    then.copy(gestureSampleMs = 8),
                    null,
                ).map { judgedThenMade(then, it) }

            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0
            // How often it samples gestures is not compared: only a slower one stops a swipe. A
            // display that no longer says how it takes touches is not taken to take them alike.
            assertEquals(listOf(ActionOutcome.Status.Ok to 1, moved, moved, ActionOutcome.Status.Ok to 1, moved), seen)
        }

    @Test
    fun aSwipeTheModelAsksForIsJudgedOnThePixelsAndOneOfThePortsOwnIsNot() =
        runTest {
            current = TouchSurface(GEOMETRY.width, GEOMETRY.height, 21, 500)
            host.show(button("OK", Rect(0, 1000, 500, 1100)))
            val port = port()
            val judged = port.snapshot(SnapshotOptions())
            host.gestures.clear()

            // 15 cells across 1000 pixels: 15 pixels, within the display's 21.
            val swipe = UiAction.Swipe(Target.Point(500, 300), Target.Point(515, 300), 300)
            val status = port.act(swipe, on = null, judged = judged.id).status to host.gestures.size
            val own = swipe(PixelPoint(500f, 500f), PixelPoint(515f, 500f))
            rules = PressRules()
            val unjudged =
                Actuator(host, SurfaceRef(0, SurfaceKind.MAIN), GEOMETRY, ScreenTimings(), injector) { false }
                    .swipe(PixelPoint(500f, 500f), PixelPoint(515f, 500f), 300)

            assertEquals(ActionOutcome.Status.Failed(inSlop()) to 0, status)
            assertEquals(notMade(), own)
            assertEquals(Actuator.Result.Done(Actuator.Via.GESTURE), unjudged)
        }

    @Test
    fun theReasonsAreAsTheModelReadsThem() =
        runTest {
            val lines =
                listOf(
                    "a swipe kept on the display within the slop" to
                        swipe(PixelPoint(990f, 500f), PixelPoint(1400f, 500f)).result,
                    "a swipe moving within the slop" to swipe(PixelPoint(500f, 500f), PixelPoint(530f, 500f)).result,
                ).map { (what, result) -> "$what: $result" } +
                    "a swipe once the display takes touches otherwise: ${judgedThenMade(
                        TouchSurface(GEOMETRY.width, GEOMETRY.height, 21, 500),
                        TouchSurface(GEOMETRY.width, GEOMETRY.height, 30, 500),
                    ).first}"

            AppGolden.assertMatches("main-display/swipe-checks.expected.txt", lines.joinToString("\n"))
        }
}
