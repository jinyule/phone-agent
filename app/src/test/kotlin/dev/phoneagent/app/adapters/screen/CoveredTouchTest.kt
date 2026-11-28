package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * A touch that may land on a window the policy never saw into is not made (COVERED): a window the
 * read leaves out (another app's accessibility overlay, the split-screen divider, a status or
 * navigation bar) or cannot read, over the point on the screen the tap was planned on or on the
 * read the action begins with, at the point and at a ref's center; and a window whose tree is read
 * but holds nothing the policy judged at the point, only a window below it does. A window the
 * read walks is judged as any other, and one that lies elsewhere changes nothing.
 */
@RunWith(AndroidJUnit4::class)
class CoveredTouchTest {
    private val host = FakeHost()

    /** The label's center, (500, 250) in 0–999 coordinates, made at the pixel (500, 501). */
    private val center = Target.Point(500, 250)

    private val label = { node("android.widget.TextView", Rect(200, 450, 800, 550)) { text = "Delete" } }

    /** Around the label's center, in pixels. */
    private val box = Rect(450, 450, 550, 550)

    private val covered = ActionOutcome.Status.StaleRef(StaleReason.COVERED) to 0
    private val made = ActionOutcome.Status.Ok to 1

    /** Another app's window of [type] over [at], holding a button there. */
    private fun otherApps(
        type: Int,
        at: Rect = box,
    ): AccessibilityWindowInfo {
        val root = node("android.widget.FrameLayout", at, OTHER).with(button("Lock", at, OTHER))
        return window(root, id = 4, layer = 5, type = type).also { shadowOf(it).setBoundsInScreen(at) }
    }

    /** Another app's window over the label's center, its root unreadable. */
    private fun unreadable(): AccessibilityWindowInfo =
        window(null, id = 4, layer = 5).also { shadowOf(it).setBoundsInScreen(box) }

    /**
     * Shows the label with [planned] (windows over the label's window), plans a tap on it, shows
     * [now] and taps: at the point, and by ref, at the label's center, which takes no click. The
     * status of each and the strokes made.
     */
    private suspend fun TestScope.tapBothWays(
        planned: () -> List<AccessibilityWindowInfo>,
        now: () -> List<AccessibilityWindowInfo> = planned,
    ): List<Pair<ActionOutcome.Status, Int>> =
        listOf(true, false).map { atPoint ->
            host.gestures.clear()
            val port = mainPort(host)
            host.show(label(), extra = planned())
            val shot = port.snapshot()
            host.show(label(), extra = now())
            val target = if (atPoint) center else Target.Ref(shot.elements.single { it.name == "Delete" }.ref)

            port.act(UiAction.Tap(target), shot.id, shot.id).status to host.gestures.size
        }

    /**
     * Shows [nodes] in the app's window with [extra] over it, plans a tap at [point] read at
     * [detail], and taps there on the same windows: the status and the strokes made.
     */
    private suspend fun TestScope.tapAt(
        point: Target.Point,
        extra: () -> List<AccessibilityWindowInfo>,
        vararg nodes: () -> AccessibilityNodeInfo,
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
    ): Pair<ActionOutcome.Status, Int> {
        host.gestures.clear()
        val port = mainPort(host)
        host.show(*nodes.map { it() }.toTypedArray(), extra = extra())
        val shot = port.snapshot(SnapshotOptions(detail = detail))
        host.show(*nodes.map { it() }.toTypedArray(), extra = extra())

        return port.act(UiAction.Tap(point), shot.id, shot.id).status to host.gestures.size
    }

    @Test
    fun anotherAppsAccessibilityOverlayOverThePointSinceThePlanGetsNoTouch() =
        runTest {
            val seen = tapBothWays({ listOf(otherApps(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) })

            assertEquals(List(2) { covered }, seen)
        }

    @Test
    fun theSplitScreenDividerOverThePointSinceThePlanGetsNoTouch() =
        runTest {
            val seen = tapBothWays({ listOf(otherApps(AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER)) })

            assertEquals(List(2) { covered }, seen)
        }

    @Test
    fun aWindowWhoseRootCannotBeReadOverThePointSinceThePlanGetsNoTouch() =
        runTest {
            val seen = tapBothWays({ listOf(unreadable()) })

            assertEquals(List(2) { covered }, seen)
        }

    @Test
    fun aWindowWhoseRootCanNoLongerBeReadWhenTheActionBeginsGetsNoTouch() =
        runTest {
            // Another app's window, read on the screen the tap was planned on, holds a button at the
            // point; when the action begins its root can no longer be read.
            val seen =
                tapBothWays(
                    planned = { listOf(otherApps(AccessibilityWindowInfo.TYPE_APPLICATION)) },
                    now = { listOf(unreadable()) },
                )

            assertEquals(List(2) { covered }, seen)
        }

    @Test
    fun anOverlayOverThePointWhenPlannedGetsNoTouchThoughItIsGoneSince() =
        runTest {
            // The policy judged a screen whose touch at the point went to a window it never saw into.
            val seen =
                tapBothWays(
                    planned = { listOf(otherApps(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) },
                    now = { emptyList() },
                )

            assertEquals(List(2) { covered }, seen)
        }

    @Test
    fun anOverlayElsewhereLeavesTheTouchAsItWas() =
        runTest {
            val elsewhere = Rect(0, 1500, 200, 1600)
            val seen = tapBothWays({ listOf(otherApps(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, elsewhere)) })

            assertEquals(List(2) { made }, seen)
        }

    @Test
    fun aSystemWindowTheReadWalksIsJudgedAsAnyOther() =
        runTest {
            // Not a bar: a small system window over the point, its button read and judged there.
            val seen = tapBothWays({ listOf(otherApps(AccessibilityWindowInfo.TYPE_SYSTEM)) })

            assertEquals(List(2) { made }, seen)
        }

    @Test
    fun aTapOnTheNavigationBarGetsNoTouchAndOneAboveItDoes() =
        runTest {
            // The back key of the navigation bar, at (200, 975), made at the pixel (200, 1951); the
            // app's button above the bar, at (200, 925).
            val strip = Rect(0, 1900, 1000, 2000)
            val bar = {
                val root =
                    node("android.widget.FrameLayout", strip, SYSTEM_UI)
                        .with(button("Back", Rect(100, 1900, 300, 2000), SYSTEM_UI))
                window(root, id = 6, layer = 10, type = AccessibilityWindowInfo.TYPE_SYSTEM).also {
                    shadowOf(it).setBoundsInScreen(strip)
                }
            }
            val above = { button("Send", Rect(100, 1800, 300, 1900)) }
            val seen =
                listOf(
                    Target.Point(200, 975),
                    Target.Point(200, 925),
                ).map { tapAt(it, { listOf(bar()) }, above) }

            assertEquals(listOf(covered, made), seen)
        }

    @Test
    fun aWindowHoldingNoTakerAtThePointGetsNoTouchForTheButtonBelowIt() =
        runTest {
            // Another app's window over the whole display, its tree read, holds nothing that takes
            // the touch; the app's button below it does, and is what the policy judged there.
            val glass = {
                window(node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER), id = 4, layer = 5)
            }
            val buy = { button("Buy", Rect(200, 450, 800, 550)) }

            assertEquals(covered, tapAt(center, { listOf(glass()) }, buy))
        }

    @Test
    fun aWindowHoldingNothingJudgedAtThePointGetsNoTouchForTheElementBelowIt() =
        runTest {
            // As above, with nothing that takes the touch on either window: the element the policy
            // judges in their stead is the label below, the smallest there, at either detail.
            val glass = {
                window(node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER), id = 4, layer = 5)
            }
            val seen =
                SnapshotDetail.entries.map { detail -> tapAt(center, { listOf(glass()) }, label, detail = detail) }

            assertEquals(List(2) { covered }, seen)
        }

    @Test
    fun aDialogOverTheScreenIsTouchedWhenBothHoldAButtonAtThePoint() =
        runTest {
            // The dialog's button and the screen's below it are both judged at the point.
            val area = Rect(100, 400, 900, 700)
            val dialog = {
                val root = node("android.widget.FrameLayout", area).with(button("OK", Rect(300, 450, 700, 550)))
                window(root, id = 2, layer = 2).also { shadowOf(it).setBoundsInScreen(area) }
            }
            val buy = { button("Buy", Rect(200, 450, 800, 550)) }

            assertEquals(made, tapAt(center, { listOf(dialog()) }, buy))
        }

    private companion object {
        const val OTHER = "com.example.other"
        const val SYSTEM_UI = "com.android.systemui"
    }
}
