package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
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
 * A swipe is made only on a display that takes touches as it did when the policy judged the swipe,
 * and is the size its pixels were worked out for, looked at again just before each level makes
 * it: the first gesture, the helper after the system refused the gesture, the helper on the
 * background display. One the display changed for since is stale (MOVED), and no level makes it.
 */
@RunWith(AndroidJUnit4::class)
class SwipeDispatchTouchTest {
    /** How the display takes touches when the swipe is judged. */
    private val then = TouchSurface(GEOMETRY.width, GEOMETRY.height, 8, 400)

    private val host = FakeHost(sizes = listOf(0, AGENT).associateWith { Size(GEOMETRY.width, GEOMETRY.height) })

    /** How the display takes touches now, as the port reads it; `null`: it does not say. */
    private var current: TouchSurface? = then

    private val reading: ScreenHost =
        object : ScreenHost by host {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface? = current
        }

    /** Strokes the helper made. */
    private var injected = 0

    private val injector =
        object : InputInjector {
            override suspend fun stroke(
                displayId: Int,
                stroke: Stroke,
            ): Boolean {
                injected++
                return true
            }

            override suspend fun key(
                displayId: Int,
                key: SystemKey,
            ): Boolean = false
        }

    private fun TestScope.port(surface: SurfaceRef = SurfaceRef(0, SurfaceKind.MAIN)) =
        AndroidScreen(
            surface = surface,
            connection = { reading },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler), injector = injector),
        )

    /** A swipe that moves off the button it goes down on: made as a swipe, with no press checked. */
    private val swipe = UiAction.Swipe(Target.Point(480, 250), Target.Point(480, 450), 300)

    /**
     * How [swipe], judged on a screen of [surface]'s display read while it took touches as [then],
     * went once [change] set up what changes when: its status, the gestures asked of the system and
     * the strokes of the helper.
     */
    private suspend fun TestScope.swiped(
        surface: SurfaceRef = SurfaceRef(0, SurfaceKind.MAIN),
        change: () -> Unit = {},
    ): Triple<ActionOutcome.Status, Int, Int> {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels).with(button("Filter", Rect(200, 450, 800, 550)))
        val displayId = surface.displayId
        host.windows = mapOf(displayId to listOf(window(root, id = 1, layer = 1, displayId = displayId)))
        val port = port(surface)
        val judged = port.snapshot(SnapshotOptions())
        change()
        host.gestures.clear()
        injected = 0
        val outcome = port.act(swipe, on = null, judged = judged.id)
        return Triple(outcome.status, host.gestures.size, injected)
    }

    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED)

    @Test
    fun aSettingChangedBeforeTheHelperTakesOverARefusedGestureStopsTheSwipe() =
        runTest {
            host.gestureAnswer = GestureAnswer.REFUSED
            val seen =
                listOf<(TouchSurface) -> TouchSurface?>(
                    { it },
                    { it.copy(longPressTimeoutMs = 350) },
                    { it.copy(touchSlopPx = 9) },
                    // The display no longer says how it takes touches.
                    { null },
                ).map { setting ->
                    swiped(change = { host.onGesture = { current = setting(then) } }).also { current = then }
                }

            // Unchanged, the helper makes the swipe the system refused.
            val stopped = Triple(moved, 1, 0)
            assertEquals(listOf(Triple(ActionOutcome.Status.Ok, 1, 1), stopped, stopped, stopped), seen)
        }

    @Test
    fun aSettingChangedBeforeTheHelperTakesOverStopsASwipeJudgedOnAScreenThatSaidNoTouch() =
        runTest {
            host.gestureAnswer = GestureAnswer.REFUSED
            val seen =
                listOf<(TouchSurface) -> TouchSurface?>(
                    { it },
                    { it.copy(touchSlopPx = 50) },
                    { it.copy(longPressTimeoutMs = 350) },
                    { null },
                ).map { setting ->
                    // Judged on a screen that did not say how its display took touches; the display
                    // says so once the action begins, and changes before the helper takes over.
                    current = null
                    swiped(change = { current = then.also { host.onGesture = { current = setting(it) } } })
                }

            val stopped = Triple(moved, 1, 0)
            assertEquals(listOf(Triple(ActionOutcome.Status.Ok, 1, 1), stopped, stopped, stopped), seen)
        }

    @Test
    fun aDisplayResizedBeforeTheHelperTakesOverARefusedGestureStopsTheSwipe() =
        runTest {
            host.gestureAnswer = GestureAnswer.REFUSED
            val seen =
                swiped(
                    change = {
                        host.onGesture = {
                            // Turned: the swipe's pixels were worked out for the display as it was.
                            host.sizes = mapOf(0 to Size(GEOMETRY.height, GEOMETRY.width))
                            current = TouchSurface(GEOMETRY.height, GEOMETRY.width, 8, 400)
                        }
                    },
                )

            assertEquals(Triple(moved, 1, 0), seen)
        }

    @Test
    fun aDisplayResizedBeforeTheHelperTakesOverStopsTheSwipeWhenItSaysNoTouch() =
        runTest {
            host.gestureAnswer = GestureAnswer.REFUSED
            // Neither when the swipe is judged nor now: only the size tells the display changed.
            current = null
            val seen =
                listOf(
                    Size(GEOMETRY.width, GEOMETRY.height),
                    // Turned.
                    Size(GEOMETRY.height, GEOMETRY.width),
                    // As wide, taller: a window resized one way only.
                    Size(GEOMETRY.width, GEOMETRY.height + 100),
                ).map { since ->
                    host.sizes = mapOf(0 to Size(GEOMETRY.width, GEOMETRY.height))
                    swiped(change = { host.onGesture = { host.sizes = mapOf(0 to since) } })
                }

            // The same size, the helper makes the swipe the system refused.
            assertEquals(listOf(Triple(ActionOutcome.Status.Ok, 1, 1), Triple(moved, 1, 0), Triple(moved, 1, 0)), seen)
        }

    @Test
    fun aSwipeOnADisplayThatTakesTouchesOtherwiseThanWhenJudgedIsForeseenStale() =
        runTest {
            val root =
                node(
                    "android.widget.FrameLayout",
                    GEOMETRY.pixels,
                ).with(button("Filter", Rect(200, 450, 800, 550)))
            host.windows = mapOf(0 to listOf(window(root, id = 1, layer = 1)))
            val port = port()
            val judged = port.snapshot(SnapshotOptions())
            val asJudged = port.staleBeforeCheck(swipe, on = null, judged = judged.id)
            current = then.copy(touchSlopPx = 9)
            host.gestures.clear()

            assertEquals(null, asJudged)
            assertEquals(StaleReason.MOVED, port.staleBeforeCheck(swipe, on = null, judged = judged.id))
            assertEquals(0 to 0, host.gestures.size to injected)
        }

    @Test
    fun aSwipeJudgedOnAScreenReadAtAnotherSizeThanTheDisplayNowIsNotMade() =
        runTest {
            val root =
                node(
                    "android.widget.FrameLayout",
                    GEOMETRY.pixels,
                ).with(button("Filter", Rect(200, 450, 800, 550)))
            host.windows = mapOf(0 to listOf(window(root, id = 1, layer = 1)))
            val port = port()
            val judged = port.snapshot(SnapshotOptions())
            // The display turned, and the latest screen was read since: no screen named as planned
            // is of another size than the display, only the judged one, by its touch's size alone.
            host.sizes = mapOf(0 to Size(GEOMETRY.height, GEOMETRY.width))
            current = then.copy(widthPx = GEOMETRY.height, heightPx = GEOMETRY.width)
            port.snapshot(SnapshotOptions())
            host.gestures.clear()

            val outcome = port.act(swipe, on = null, judged = judged.id)

            assertEquals(Triple(moved, 0, 0), Triple(outcome.status, host.gestures.size, injected))
        }

    @Test
    fun aSettingChangedAfterTheActionBeganStopsTheFirstGesture() =
        runTest {
            val seen =
                swiped(
                    change = {
                        // The first time the port watches for events: after the display was read for
                        // the action, before the gesture.
                        host.onEvents = {
                            host.onEvents = {}
                            current = then.copy(longPressTimeoutMs = 350)
                        }
                    },
                )

            assertEquals(Triple(moved, 0, 0), seen)
        }

    @Test
    fun aSettingChangedAfterTheActionBeganStopsTheHelperOnTheBackgroundDisplay() =
        runTest {
            val agent = SurfaceRef(AGENT, SurfaceKind.AGENT)
            val seen =
                listOf(false, true).map { changes ->
                    current = then
                    swiped(agent) {
                        host.onEvents = {
                            host.onEvents = {}
                            if (changes) current = then.copy(touchSlopPx = 9)
                        }
                    }
                }

            assertEquals(listOf(Triple(ActionOutcome.Status.Ok, 0, 1), Triple(moved, 0, 0)), seen)
        }

    private companion object {
        /** The background display. */
        const val AGENT = 11
    }
}
