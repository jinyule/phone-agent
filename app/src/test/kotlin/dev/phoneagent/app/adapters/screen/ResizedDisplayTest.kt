package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

/**
 * A touch at a point the planned snapshot gives (a tap at coordinates, a swipe, a tap by ref made
 * as a touch at the element's center) is not made when the display is no longer the size that
 * snapshot says it was read at: the point may lie on something else now, and the policy judged
 * what lay there then. The action is stale (MOVED), with no gesture and no injection. A snapshot
 * that does not say its display's size is not compared, and a press by node action is no touch.
 */
@RunWith(AndroidJUnit4::class)
class ResizedDisplayTest {
    private val helper = FakeHelperCore()

    @Test
    fun afterTheMainDisplayTurnedATapAtCoordinatesOnTheBarIsNotMade() =
        runTest {
            val host = FakeHost(sizes = mapOf(MAIN_DISPLAY to PORTRAIT))
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null)
            host.showOn(MAIN_DISPLAY, PORTRAIT, bar(Rect(0, 1000, 540, 1100), Rect(540, 1000, 1080, 1100)))
            val planned = port.snapshot(SnapshotOptions())
            // Turned, the same cell is at (601.2, 471.42) px, on "删除".
            turn(host, MAIN_DISPLAY, bar(Rect(1200, 420, 2400, 520), Rect(0, 420, 1200, 520)))

            val tap = port.act(UiAction.Tap(Target.Point(250, 436)), planned.id, judged = null)

            assertMoved(tap.status)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
            assertEquals(
                "a point planned on ${planned.id} is stale: MOVED (the display is 2400x1080, not 1080x2400)",
                ShadowLog.getLogsForTag(AndroidScreen.TAG).single().msg,
            )
        }

    @Test
    fun afterTheMainDisplayTurnedASwipeOrALongPressAtCoordinatesIsNotMade() =
        runTest {
            val host = FakeHost(sizes = mapOf(MAIN_DISPLAY to PORTRAIT))
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null)
            host.showOn(MAIN_DISPLAY, PORTRAIT, page(PORTRAIT, clickable = false))
            val planned = port.snapshot(SnapshotOptions())
            turn(host, MAIN_DISPLAY, page(LANDSCAPE, clickable = false))

            val swipe =
                port.act(
                    UiAction.Swipe(Target.Point(500, 800), Target.Point(500, 200), 300),
                    planned.id,
                    judged = null,
                )
            val long = port.act(UiAction.Tap(Target.Point(500, 500), long = true), on = null, judged = null)

            assertMoved(swipe.status)
            assertMoved(long.status)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
        }

    @Test
    fun afterTheMainDisplayTurnedATapByRefMadeAsATouchAtItsCenterIsNotMade() =
        runTest {
            val host = FakeHost(sizes = mapOf(MAIN_DISPLAY to PORTRAIT))
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null)
            host.showOn(MAIN_DISPLAY, PORTRAIT, page(PORTRAIT, clickable = false))
            val planned = port.snapshot(SnapshotOptions())
            val view = planned.elements.single { it.name == PAGE }
            turn(host, MAIN_DISPLAY, page(LANDSCAPE, clickable = false))

            val tap = port.act(UiAction.Tap(Target.Ref(view.ref)), planned.id, judged = null)

            assertMoved(tap.status)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
            assertEquals(
                "@${view.ref} planned on ${planned.id} is stale: MOVED " +
                    "(the touch at its center, the display is 2400x1080, not 1080x2400)",
                ShadowLog.getLogsForTag(AndroidScreen.TAG).single().msg,
            )
        }

    @Test
    fun afterTheBackgroundDisplayWasResizedNothingIsInjected() =
        runTest {
            val host = FakeHost(sizes = mapOf(HELPER_DISPLAY to PORTRAIT))
            val port = port(host, SurfaceRef(HELPER_DISPLAY, SurfaceKind.AGENT), HelperInput(helper))
            host.showOn(HELPER_DISPLAY, PORTRAIT, page(PORTRAIT, clickable = false))
            val planned = port.snapshot(SnapshotOptions())
            val view = planned.elements.single { it.name == PAGE }
            turn(host, HELPER_DISPLAY, page(LANDSCAPE, clickable = false))

            val outcomes =
                listOf(
                    UiAction.Tap(Target.Point(250, 436)),
                    UiAction.Swipe(Target.Point(500, 800), Target.Point(500, 200), 300),
                    UiAction.Tap(Target.Ref(view.ref)),
                ).map { port.act(it, planned.id, judged = null) }

            outcomes.forEach { assertMoved(it.status) }
            assertEquals(0, helper.strokes.size)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
        }

    @Test
    fun afterTheBackgroundDisplayChangedOnlyItsHeightOrOnlyItsWidthNothingIsInjected() =
        runTest {
            val moved = List(3) { StaleReason.MOVED }

            assertEquals(
                listOf(moved to 0, moved to 0),
                listOf(resizedTo(Size(1080, 2000)), resizedTo(Size(1200, 2400))),
            )
        }

    @Test
    fun aSnapshotThatDoesNotSayItsDisplaysSizeIsNotComparedAndTheTouchIsMade() =
        runTest {
            val host = FakeHost(sizes = mapOf(MAIN_DISPLAY to PORTRAIT))
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null, touches = false)
            host.showOn(MAIN_DISPLAY, PORTRAIT, page(PORTRAIT, clickable = false))
            val planned = port.snapshot(SnapshotOptions())
            turn(host, MAIN_DISPLAY, page(LANDSCAPE, clickable = false))

            val tap = port.act(UiAction.Tap(Target.Point(250, 436)), planned.id, judged = null)

            assertEquals(null, planned.touch)
            assertTrue("${tap.status}", tap.status !is ActionOutcome.Status.StaleRef)
            assertEquals(listOf(MAIN_DISPLAY), host.gestures.map { it.first })
        }

    @Test
    fun aTapByRefANodeTakesIsPressedAfterTheDisplayTurned() =
        runTest {
            val host = FakeHost(sizes = mapOf(MAIN_DISPLAY to PORTRAIT))
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null)
            host.showOn(MAIN_DISPLAY, PORTRAIT, page(PORTRAIT, clickable = true))
            val planned = port.snapshot(SnapshotOptions())
            val turned = page(LANDSCAPE, clickable = true)
            turn(host, MAIN_DISPLAY, turned)

            val tap =
                port.act(
                    UiAction.Tap(Target.Ref(planned.elements.single { it.name == PAGE }.ref)),
                    planned.id,
                    judged = null,
                )

            assertTrue("${tap.status}", tap.status !is ActionOutcome.Status.StaleRef)
            assertTrue("clicked", turned.clicked)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), host.gestures)
        }

    private fun assertMoved(status: ActionOutcome.Status) {
        assertEquals(StaleReason.MOVED, (status as? ActionOutcome.Status.StaleRef)?.reason)
    }

    /**
     * A port on [surface] of [host]; its display takes touches as a phone of its size would, or,
     * unless [touches], does not say how.
     */
    private fun TestScope.port(
        host: FakeHost,
        surface: SurfaceRef,
        injector: InputInjector?,
        touches: Boolean = true,
    ): AndroidScreen {
        val touching =
            object : ScreenHost by host {
                override fun touchOf(
                    displayId: Int,
                    size: Size,
                ): TouchSurface? = TouchSurface(size.width, size.height, SLOP_PX, LONG_PRESS_MS).takeIf { touches }
            }
        return AndroidScreen(
            surface = surface,
            connection = { touching },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(injector = injector, io = StandardTestDispatcher(testScheduler)),
        )
    }

    /**
     * A tap at coordinates, a swipe and a tap by ref made as a touch at the element's center,
     * planned on the background display at [PORTRAIT] and made once it is [next]: why each is
     * stale (`null` when it is not), and how many strokes the helper got for them.
     */
    private suspend fun TestScope.resizedTo(next: Size): Pair<List<StaleReason?>, Int> {
        val host = FakeHost(sizes = mapOf(HELPER_DISPLAY to PORTRAIT))
        val port = port(host, SurfaceRef(HELPER_DISPLAY, SurfaceKind.AGENT), HelperInput(helper))
        host.showOn(HELPER_DISPLAY, PORTRAIT, page(PORTRAIT, clickable = false))
        val planned = port.snapshot(SnapshotOptions())
        val view = planned.elements.single { it.name == PAGE }
        host.sizes = mapOf(HELPER_DISPLAY to next)
        host.showOn(HELPER_DISPLAY, next, page(next, clickable = false))
        val strokes = helper.strokes.size
        val outcomes =
            listOf(
                UiAction.Tap(Target.Point(250, 436)),
                UiAction.Swipe(Target.Point(500, 800), Target.Point(500, 200), 300),
                UiAction.Tap(Target.Ref(view.ref)),
            ).map { port.act(it, planned.id, judged = null) }
        return outcomes.map { (it.status as? ActionOutcome.Status.StaleRef)?.reason } to helper.strokes.size - strokes
    }

    /** Turns [displayId] of [host] to [LANDSCAPE], showing [content] there. */
    private fun turn(
        host: FakeHost,
        displayId: Int,
        content: AccessibilityNodeInfo,
    ) {
        host.sizes = mapOf(displayId to LANDSCAPE)
        host.showOn(displayId, LANDSCAPE, content)
        ShadowLog.clear()
    }

    /** A bar that takes no clicks, "取消" at [cancel] and "删除" at [delete]. */
    private fun bar(
        cancel: Rect,
        delete: Rect,
    ): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", Rect(cancel).apply { union(delete) }) { contentDescription = BAR }
            .with(button("取消", cancel), button("删除", delete))

    /** A view named [PAGE] over the whole display of [size], which takes clicks when [clickable]. */
    private fun page(
        size: Size,
        clickable: Boolean,
    ): AccessibilityNodeInfo =
        node("android.view.View", Rect(0, 0, size.width, size.height)) {
            contentDescription = PAGE
            isClickable = clickable
        }

    /** Shows [content] under a full-display root in an application window over all of [displayId], of [size]. */
    private fun FakeHost.showOn(
        displayId: Int,
        size: Size,
        content: AccessibilityNodeInfo,
    ) {
        val pixels = Rect(0, 0, size.width, size.height)
        val root = node("android.widget.FrameLayout", pixels).with(content)
        val window = window(root, id = 1, layer = 1, displayId = displayId)
        shadowOf(window).setBoundsInScreen(pixels)
        windows = mapOf(displayId to listOf(window))
    }
}

private val PORTRAIT = Size(1080, 2400)
private val LANDSCAPE = Size(2400, 1080)

private const val MAIN_DISPLAY = 0

/** The background display the helper injects into. */
private const val HELPER_DISPLAY = 11

private const val BAR = "操作栏"
private const val PAGE = "页面"
private const val SLOP_PX = 24
private const val LONG_PRESS_MS = 400
