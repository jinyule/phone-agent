package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.graphics.Region
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * The window a touch goes to is told from every window a touch may land on, by the part of the
 * display each one takes touches on: a window whose place is not known may be over the point, a
 * point no window takes is not the same as another such point, a touch that may reach this app's
 * own window is not made, and a hole in a window's touch area lets the touch through to the one
 * below.
 */
@RunWith(AndroidJUnit4::class)
class TouchWindowTest {
    private val host = FakeHost()

    /** The label's center, (500, 250) in 0–999 coordinates, made at the pixel (500, 501). */
    private val center = Target.Point(500, 250)

    private val label = { node("android.widget.TextView", Rect(200, 450, 800, 550)) { text = "Delete" } }

    /** Another app's window at [layer], holding nothing that takes a touch. */
    private fun other(
        id: Int,
        layer: Int,
    ): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels, "com.example.other"), id = id, layer = layer)

    /**
     * Another app's window over the whole display, at layer 7, taking touches everywhere but
     * around the label: its area has a hole there.
     */
    private fun holed(): AccessibilityWindowInfo =
        other(id = 7, layer = 7).also {
            val area = Region(GEOMETRY.pixels).apply { op(Rect(400, 450, 600, 550), Region.Op.DIFFERENCE) }
            shadowOf(it).setBoundsInScreen(null)
            AccessibilityWindowInfo::class.java.getMethod("setRegionInScreen", Region::class.java).invoke(it, area)
        }

    /**
     * Shows the label, plans a tap on it, shows [now] (windows over the label's window) and taps:
     * at the point, and by ref at the label's center, which is made on the pixel (499, 499). The
     * status of each and the strokes made.
     */
    private suspend fun TestScope.tapBothWays(
        planned: List<AccessibilityWindowInfo> = emptyList(),
        now: () -> List<AccessibilityWindowInfo>,
    ): List<Pair<ActionOutcome.Status, Int>> =
        listOf(true, false).map { atPoint ->
            host.gestures.clear()
            val port = mainPort(host)
            host.show(label(), extra = planned)
            val shot = port.snapshot()
            host.show(label(), extra = now())
            val target = if (atPoint) center else Target.Ref(shot.elements.single { it.name == "Delete" }.ref)

            port.act(UiAction.Tap(target), shot.id, shot.id).status to host.gestures.size
        }

    @Test
    fun aWindowWhosePlaceIsNotKnownMayBeOverThePoint() =
        runTest {
            // Another app's window with no place given for it comes up over the label's window. Its
            // tree is read: which window the touch goes to is not known (MOVED). Its root cannot be
            // read: the touch may go to a window the policy never saw into (COVERED).
            val seen =
                listOf(true, false).map { readable ->
                    tapBothWays {
                        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, "com.example.other")
                        listOf(
                            window(root.takeIf { readable }, id = 2, layer = 5).also {
                                shadowOf(it).setBoundsInScreen(Rect())
                            },
                        )
                    }
                }

            val stale = { reason: StaleReason -> List(2) { ActionOutcome.Status.StaleRef(reason) to 0 } }
            assertEquals(listOf(stale(StaleReason.MOVED), stale(StaleReason.COVERED)), seen)
        }

    @Test
    fun aPointNoWindowTakesIsNotTheSameOnTwoScreens() =
        runTest {
            // The label's window takes touches on the top fifth of the display only, on both
            // screens: no window takes the touch at the label.
            val top = Rect(0, 0, 1000, 400)
            val seen =
                listOf(true, false).map { atPoint ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    val show = {
                        host.show(label())
                        host.windows
                            .getValue(0)
                            .single()
                            .let { shadowOf(it).setBoundsInScreen(top) }
                    }
                    show()
                    val shot = port.snapshot()
                    show()
                    val target = if (atPoint) center else Target.Ref(shot.elements.single { it.name == "Delete" }.ref)

                    port.act(UiAction.Tap(target), shot.id, shot.id).status to host.gestures.size
                }

            assertEquals(List(2) { ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0 }, seen)
        }

    @Test
    fun theCheckDoesNotTakeAPointNoWindowTakesForTheSameWindow() {
        // The check alone, without the look just before the touch: the label's window takes
        // touches on the top fifth of the display only, on the screen and on the read, so no window
        // takes the touch at the label's center. Over the whole display, it takes it there.
        val seen =
            listOf(Rect(0, 0, 1000, 400), GEOMETRY.pixels).map { area ->
                host.show(label())
                host.windows
                    .getValue(0)
                    .single()
                    .let { shadowOf(it).setBoundsInScreen(area) }
                val read = ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
                val elements = read.elements.map(ReadElement::element)
                val pairing = RefCarrier.Pairing(elements.map(UiElement::ref), emptySet(), emptySet())
                val screen = Seen(elements, read.touchWindows, pairing, SnapshotDetail.BRIEF, emptyMap())

                PointCheck.check(listOf(screen), read, Touch(center, GEOMETRY.toPixel(center), long = false), OWN)
            }

        assertEquals(listOf(StaleReason.MOVED, null), seen)
    }

    @Test
    fun aTouchThatMayReachThisAppsOwnOverlayIsNotMade() =
        runTest {
            // This app's accessibility overlay lies over the label, there since the plan: the tap
            // there, a press by ref at the label's center, and a swipe starting there, would touch
            // this app. One whose place is not known may lie there too.
            fun overlay(bounds: Rect): AccessibilityWindowInfo =
                window(
                    node("android.view.View", Rect(450, 480, 550, 560), OWN),
                    id = 9,
                    layer = 9,
                    type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                ).also { shadowOf(it).setBoundsInScreen(bounds) }
            val refused = ActionOutcome.Status.Refused("PhoneAgent does not operate its own screens")
            val seen =
                listOf(Rect(450, 480, 550, 560), Rect()).map { bounds ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    val windows = listOf(overlay(bounds))
                    host.show(label(), extra = windows)
                    val shot = port.snapshot()
                    val tap = port.act(UiAction.Tap(center), shot.id, shot.id).status
                    // By ref, at the center of the label, which takes no click.
                    val ref = Target.Ref(shot.elements.single { it.name == "Delete" }.ref)
                    val press = port.act(UiAction.Tap(ref), shot.id, shot.id).status
                    val swipe =
                        port
                            .act(
                                UiAction.Swipe(center, Target.Point(500, 100), 300),
                                shot.id,
                                judged = null,
                            ).status
                    listOf(tap, press, swipe) to host.gestures.size
                }

            assertEquals(List(2) { listOf(refused, refused, refused) to 0 }, seen)
        }

    @Test
    fun aHoleInAWindowsTouchAreaLetsTheTouchThroughToTheWindowBelow() =
        runTest {
            // On both screens the holed window lies over the label's. Below the hole, another
            // app's window comes up over the label's: the touch goes through the hole to it.
            val seen = tapBothWays(planned = listOf(holed())) { listOf(holed(), other(id = 3, layer = 3)) }

            assertEquals(List(2) { ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0 }, seen)
        }

    @Test
    fun aHoleInAWindowsTouchAreaKeepsTheWindowBelowWhenNothingCameUp() =
        runTest {
            // The touch goes through the hole to the label's window, on both screens.
            val seen = tapBothWays(planned = listOf(holed())) { listOf(holed()) }

            assertEquals(List(2) { ActionOutcome.Status.Ok to 1 }, seen)
        }
}
