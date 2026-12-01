package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * A touch that may land on a window the policy never saw into is not made (COVERED): a window the
 * read leaves out (another app's accessibility overlay, the split-screen divider, a status or
 * navigation bar) or cannot read, over the point on the screen the tap was planned on or on the
 * read the action begins with, at the point and at a ref's center; and a window whose tree is read
 * but holds nothing the policy judged at the point, only a window below it does. A window the
 * read walks is judged as any other, and one that lies elsewhere changes nothing. A point where
 * the policy judged nothing at all, on a window the read walked, is tapped; not one on a window
 * the read's node budget ran out in, nor one where something came up since the plan, though it
 * takes no touch. Each screen is judged at its own detail, a point planned on an older screen at
 * one detail and judged on the latest at another too.
 */
@RunWith(AndroidJUnit4::class)
class CoveredTouchTest {
    private val host = FakeHost()

    /** The label's center, (500, 250) in 0–999 coordinates, made at the pixel (500, 501). */
    private val center = Target.Point(500, 250)

    private val label = { node("android.widget.TextView", Rect(200, 450, 800, 550)) { text = "Delete" } }

    /** Around the label's center, in pixels. */
    private val box = Rect(450, 450, 550, 550)

    /** A strip at the top of the display, away from the label's center. */
    private val top = Rect(0, 0, 1000, 300)

    private val covered = ActionOutcome.Status.StaleRef(StaleReason.COVERED) to 0
    private val made = ActionOutcome.Status.Ok to 1
    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0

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

    @Test
    fun anEmptyPointOfAWalkedWindowIsTapped() =
        runTest {
            // The policy judged nothing there, at either detail: the app's window takes touches
            // over the whole display, its tree holds only a strip at the top.
            val seen = SnapshotDetail.entries.map { tapSparse(it) { listOf(sparse(APP, 1, 1, top, home())) } }

            assertEquals(List(2) { true to made }, seen)
        }

    @Test
    fun aWalkedWindowEmptyAtThePointIsTappedUnlessTheOnlyCandidateLiesBelow() =
        runTest {
            // Another app's window over the whole display, its tree read, holds only a strip at the
            // top; below it the app's window holds a strip at the bottom, or the label at the point,
            // which the policy judges there in the stead of an element taking the touch.
            val glass = { sparse(OTHER, 4, 5, top, home()) }
            val bottom = Rect(0, 1500, 1000, 2000)
            val below =
                listOf(
                    { sparse(APP, 1, 1, bottom, home(bottom)) },
                    { sparse(APP, 1, 1, Rect(0, 400, 1000, 600), label()) },
                )
            val seen = below.map { app -> SnapshotDetail.entries.map { tapSparse(it) { listOf(glass(), app()) } } }

            assertEquals(listOf(List(2) { true to made }, List(2) { false to covered }), seen)
        }

    @Test
    fun anEmptyPointOfAWindowTheNodeBudgetRanOutInGetsNoTouch() =
        runTest {
            // The app's window holds more nodes than the read's budget before the button at the
            // point: the read shows nothing there, but that is not what the policy saw of an
            // empty point.
            val hidden = { node("android.view.View", Rect(0, 1500, 1000, 1600)) { isVisibleToUser = false } }
            val delete = { button("Delete", box) }
            val nodes = List(ScreenReader.MAX_NODES) { hidden } + delete
            val seen = SnapshotDetail.entries.map { tapAt(center, { emptyList() }, *nodes.toTypedArray(), detail = it) }

            assertEquals(List(2) { covered }, seen)
        }

    /**
     * A window over the label, its tree read, holding an unnamed container at (500, 300), which
     * only the full detail shows; the app's label lies below it. Plans a tap there on a screen
     * read at [planned], judges it on a screen read next at [judged] (`null`: the same screen),
     * and taps: the status and the strokes made.
     */
    private suspend fun TestScope.tapOnDetails(
        planned: SnapshotDetail,
        judged: SnapshotDetail?,
    ): Pair<ActionOutcome.Status, Int> {
        val area = Rect(300, 400, 700, 800)
        val top = {
            val inner = node("android.view.View", Rect(460, 560, 540, 640), OTHER)
            val outer = node("android.view.View", Rect(450, 550, 550, 650), OTHER).with(inner)
            val root = node("android.widget.FrameLayout", area, OTHER).with(outer)
            window(root, id = 4, layer = 5).also { shadowOf(it).setBoundsInScreen(area) }
        }
        val below = { node("android.widget.TextView", Rect(200, 500, 800, 700)) { text = "Delete" } }
        host.gestures.clear()
        val port = mainPort(host)
        host.show(below(), extra = listOf(top()))
        val plan = port.snapshot(SnapshotOptions(detail = planned))
        val verdict = judged?.let { port.snapshot(SnapshotOptions(detail = it)) } ?: plan

        return port.act(UiAction.Tap(Target.Point(500, 300)), plan.id, verdict.id).status to host.gestures.size
    }

    @Test
    fun aPointPlannedOnAnOlderFullScreenWithTheVerdictOnTheLatestBriefOneGetsNoTouch() =
        runTest {
            // The plan judged the container, of the window the touch goes to; the verdict, on a
            // screen that does not show it, the label below.
            assertEquals(covered, tapOnDetails(SnapshotDetail.FULL, SnapshotDetail.BRIEF))
        }

    @Test
    fun aPointPlannedAndJudgedOnOneScreenGetsATouchAsItsDetailShowsTheWindowOverTheLabel() =
        runTest {
            // At full detail the container is judged there; at brief detail, the label below.
            val seen = listOf(SnapshotDetail.FULL, SnapshotDetail.BRIEF).map { tapOnDetails(it, judged = null) }

            assertEquals(listOf(made, covered), seen)
        }

    /** A text "Home" at the top of [area]. */
    private fun home(area: Rect = top): AccessibilityNodeInfo =
        node("android.widget.TextView", Rect(area.left + 100, area.top + 100, area.right - 100, area.top + 170)) {
            text = "Home"
        }

    /**
     * A window of [pkg] taking touches over the whole display, [id] at [layer], whose tree holds
     * [nodes] under a root at [bounds] only.
     */
    private fun sparse(
        pkg: String,
        id: Int,
        layer: Int,
        bounds: Rect,
        vararg nodes: AccessibilityNodeInfo,
    ): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", bounds, pkg).with(*nodes), id = id, layer = layer)

    /**
     * Shows [windows], plans a tap at [center] read at [detail], and taps there on the same
     * windows: whether the plan shows no element at the point, the status and the strokes made.
     */
    private suspend fun TestScope.tapSparse(
        detail: SnapshotDetail,
        windows: () -> List<AccessibilityWindowInfo>,
    ): Pair<Boolean, Pair<ActionOutcome.Status, Int>> {
        host.gestures.clear()
        val port = mainPort(host)
        host.windows = mapOf(0 to windows())
        val shot = port.snapshot(SnapshotOptions(detail = detail))
        host.windows = mapOf(0 to windows())
        val empty = shot.elements.none { it.holds(center) }

        return empty to (port.act(UiAction.Tap(center), shot.id, shot.id).status to host.gestures.size)
    }

    /**
     * Plans a tap at (500, 300) on a page holding only a heading, read at [detail], then shows the
     * page with a text over the point that takes no touch, and taps: what the plan shows at the
     * point, the text as the fresh read shows it, and the status with the strokes made.
     */
    private suspend fun TestScope.tapWhereATextCameUp(
        detail: SnapshotDetail,
    ): Triple<List<UiElement>, UiElement, Pair<ActionOutcome.Status, Int>> {
        val point = Target.Point(500, 300)
        val port = mainPort(host)
        val heading = { node("android.widget.TextView", Rect(100, 100, 900, 170)) { text = "记录" } }
        host.show(heading())
        val planned = port.snapshot(SnapshotOptions(detail = detail))
        host.show(heading(), node("android.widget.TextView", Rect(200, 550, 800, 650)) { text = "删除全部记录" })
        val text = port.snapshot(SnapshotOptions(detail = detail)).elements.single { it.name == "删除全部记录" }
        val outcome = port.act(UiAction.Tap(point), planned.id, planned.id).status to host.gestures.size
        return Triple(planned.elements.filter { it.holds(point) }, text, outcome)
    }

    @Test
    fun aBriefEmptyPointThatGainsANonClickableElementGetsNoTouch() =
        runTest {
            val (plannedThere, text, outcome) = tapWhereATextCameUp(SnapshotDetail.BRIEF)

            assertEquals(emptyList<UiElement>(), plannedThere)
            assertTrue(text.holds(Target.Point(500, 300)))
            assertFalse(ElementState.CLICKABLE in text.states)
            assertEquals(moved, outcome)
        }

    @Test
    fun aFullPointThatGainsANonClickableElementGetsNoTouch() =
        runTest {
            // At FULL the page's root is judged at the point when planned; the text is judged there now.
            val (plannedThere, _, outcome) = tapWhereATextCameUp(SnapshotDetail.FULL)

            assertEquals(listOf(null), plannedThere.map { it.name })
            assertEquals(moved, outcome)
        }

    private fun UiElement.holds(point: Target.Point): Boolean =
        point.x in bounds.left..bounds.right && point.y in bounds.top..bounds.bottom

    private companion object {
        const val OTHER = "com.example.other"
        const val SYSTEM_UI = "com.android.systemui"
    }
}
