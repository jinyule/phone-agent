package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenPixels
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * Whether a swipe presses where it starts is asked of what a touch going down there may land on
 * in every cell it may go down in, as the policy judges it ([PointCheck.takers]): on a screen the
 * port remembers, the cells by the touch it says ([ScreenPixels.region]), so many either way of
 * the start when it says none; on the read the action begins with, the cells by the display's
 * size, that of the pixel the touch is made at among them. On an axis shorter than 1000 pixels a
 * cell may hold no pixel, and a touch there goes down in the cell of a pixel before it: a swipe
 * from such a cell along a button there presses the button.
 */
@RunWith(AndroidJUnit4::class)
class SwipeStartCellsTest {
    private val size = Size(720, 1600)
    private val host = FakeHost(sizes = mapOf(0 to size))

    /** How the 720 × 1600 display takes touches. */
    private var touch: TouchSurface? = TouchSurface(size.width, size.height, 24, 400)

    private val reading: ScreenHost =
        object : ScreenHost by host {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface? = touch
        }

    private fun TestScope.port() =
        AndroidScreen(
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            connection = { reading },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
        )

    /** Shows [nodes] under a full-display root on the 720 × 1600 display. */
    private fun show(vararg nodes: AccessibilityNodeInfo) {
        val pixels = Rect(0, 0, size.width, size.height)
        val window = window(node("android.widget.FrameLayout", pixels).with(*nodes), id = 1, layer = 1)
        shadowOf(window).setBoundsInScreen(pixels)
        host.windows = mapOf(0 to listOf(window))
    }

    /**
     * A button along the left edge, pixels 0–35 across (cells 0–48): cell 49 holds no pixel, and a
     * touch there goes down on pixel 35, the button's last.
     */
    private fun edgeButton(name: String): AccessibilityNodeInfo = button(name, Rect(0, 1000, 36, 1100), viewId = "edge")

    /** From cell 49, which holds no pixel, down along [edgeButton]. */
    private val fromTheGap = UiAction.Swipe(Target.Point(49, 630), Target.Point(49, 680), 300)

    /** How [action] went: its status and the gestures made. */
    private fun ActionOutcome.went(): Pair<ActionOutcome.Status, Int> = status to host.gestures.size

    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0

    /**
     * [action] judged on the screen [judged] shows and made once [now] shows: as the runtime passes
     * a swipe, naming no screen but the judged one; a tap names it as planned too.
     */
    private suspend fun TestScope.judgedThenMade(
        action: UiAction,
        judged: () -> Unit,
        now: () -> Unit,
    ): Pair<ActionOutcome.Status, Int> {
        judged()
        val port = port()
        val screen = port.snapshot(SnapshotOptions())
        now()
        host.gestures.clear()
        val on = if (action is UiAction.Tap) screen.id else null
        return port.act(action, on = on, judged = screen.id).went()
    }

    @Test
    fun aButtonChangedWhereASwipeFromACellWithNoPixelGoesDownGetsNoSwipe() =
        runTest {
            val seen = judgedThenMade(fromTheGap, { show(edgeButton("Cancel")) }, { show(edgeButton("Delete")) })

            // The touch at cell 49 goes down on the button's last pixel, in cell 48.
            assertEquals(48, ScreenPixels.cellOf(ScreenPixels.aim(49, size.width), size.width))
            assertEquals(moved, seen)
        }

    @Test
    fun aControlChangedAtThePixelASwipeGoesDownOnInTheCellBeforeGetsNoSwipe() =
        runTest {
            touch = TouchSurface(size.width, size.height, 8, 400)
            // Cell 499 of 720 goes down on pixel 359, in cell 498, the filter's last column.
            val swipe = UiAction.Swipe(Target.Point(499, 250), Target.Point(450, 250), 50)

            fun filter(
                name: String,
                id: String,
            ) = show(button(name, Rect(200, 350, 360, 450), viewId = id))
            val seen = judgedThenMade(swipe, { filter("First filter", "first") }, { filter("Second filter", "second") })

            assertEquals(498, ScreenPixels.cellOf(ScreenPixels.aim(499, size.width), size.width))
            assertEquals(moved, seen)
        }

    @Test
    fun onAnUnchangedScreenASwipeFromACellWithNoPixelGoesAsATapThereDoes() =
        runTest {
            val unchanged = { show(edgeButton("Cancel")) }
            val swiped = judgedThenMade(fromTheGap, unchanged, unchanged)
            val tapped = judgedThenMade(UiAction.Tap(fromTheGap.from), unchanged, unchanged)

            // The screens find nothing at cell 49, the read the button at pixel 35: they differ,
            // and neither is made, the more cautious side.
            assertEquals(listOf(moved, moved), listOf(swiped, tapped))
        }

    @Test
    fun aSwipeThatPressesOnlyOnTheReadInACellBeforeItsStartIsChecked() =
        runTest {
            val text = node("android.widget.TextView", Rect(0, 200, 720, 300)) { text = "Welcome" }
            val seen = judgedThenMade(fromTheGap, { show(text) }, { show(text, edgeButton("Delete")) })

            assertEquals(moved, seen)
        }

    @Test
    fun aSwipeThatPressesOnlyOnTheJudgedScreenInACellBeforeItsStartIsChecked() =
        runTest {
            // Now a short button at pixel 35 only: the swipe goes down on it and moves off it.
            val short = button("Delete", Rect(30, 1000, 36, 1010), viewId = "short")
            val seen = judgedThenMade(fromTheGap, { show(edgeButton("Cancel")) }, { show(short) })

            assertEquals(moved, seen)
        }

    @Test
    fun onAScreenThatSaysNoTouchSoManyCellsEitherWayOfTheStartCount() =
        runTest {
            // The default display of 1000 × 2000 pixels, saying no touch: the button ends at cell
            // 475, four before the start, and a touch at the start is made at its own cell.
            val wide = FakeHost()
            val port = mainPort(wide)
            val remove = { button("Remove", Rect(200, 450, 476, 550), viewId = "remove") }
            wide.show(remove())
            val judged = port.snapshot()
            // The first time the port watches for events, after the check: a window comes up.
            wide.onEvents = {
                wide.onEvents = {}
                val popup = node("android.widget.FrameLayout", GEOMETRY.pixels, "com.example.other")
                wide.show(remove(), extra = listOf(window(popup, id = 2, layer = 2)))
            }

            val outcome = port.act(UiAction.Swipe(Target.Point(479, 250), Target.Point(479, 290), 300), null, judged.id)

            // It presses the button as the policy judges it, so the window at its start is looked at.
            assertEquals(moved, outcome.status to wide.gestures.size)
        }
}
