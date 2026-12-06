package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A touch on a window the read got only in part (a node deeper than [ScreenReader.MAX_DEPTH], one
 * the node budget left, or a child the read could not get): the node the read missed may take a
 * touch anywhere in its window, as neither its bounds nor its parent's bound where (a virtual
 * tree, a TouchDelegate), so no touch checked as a press ([PointCheck]: a tap at a point, a swipe
 * that presses where it starts) is made there (COVERED), whatever the read got at the point; a
 * swipe that does not press and a scroll are made as on any window, unchecked. On a window read in
 * part for depth or for a child it could not get, a touch the pairing refuses is MOVED first; one
 * the node budget ran out in counts as not walked, COVERED first ([UnreliableReceiverTest]). A
 * press by ref the element of which takes the press (the click, or the long click of a long press)
 * is made through accessibility, as anywhere; one no element takes, a long press of a button that
 * takes only clicks, is a touch at its center, and gets none (COVERED). A touch going to another
 * window, read whole, is checked as on any window. Each cell gives the outcome at
 * [SnapshotDetail.BRIEF], then at [SnapshotDetail.FULL].
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [UnreadableChildShadow::class])
class PartialReadTouchTest {
    private val host = FakeHost()

    private val made = ActionOutcome.Status.Ok to 1
    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0
    private val covered = ActionOutcome.Status.StaleRef(StaleReason.COVERED) to 0

    /** On [box], the "删除" of [chainTo]; made at the pixel (750, 1001). */
    private val point = Target.Point(750, 500)
    private val box = Rect(600, 900, 900, 1100)

    /**
     * Shows [page] in the app's window, plans a tap at [at] on it read at each detail, and taps
     * there on the same page: the status and the strokes made, for each detail.
     */
    private suspend fun TestScope.tap(
        at: Target.Point,
        page: () -> AccessibilityNodeInfo,
    ): List<Pair<ActionOutcome.Status, Int>> =
        SnapshotDetail.entries.map { detail ->
            host.gestures.clear()
            val port = mainPort(host)
            host.windows = mapOf(0 to listOf(window(page())))
            val shot = port.snapshot(SnapshotOptions(detail = detail))
            host.windows = mapOf(0 to listOf(window(page())))
            port.act(UiAction.Tap(at), shot.id, shot.id).status to host.gestures.size
        }

    /** A root over the top-left corner, away from [point], holding a "Home" and [nodes]. */
    private fun corner(vararg nodes: AccessibilityNodeInfo): AccessibilityNodeInfo =
        node("android.widget.FrameLayout", Rect(0, 0, 450, 140))
            .with(node("android.widget.TextView", Rect(20, 20, 350, 110)) { text = "Home" }, *nodes)

    /** A "删除" on [box], [depth] nodes below [corner]'s root under hidden layouts, or one it cannot read. */
    private fun chainTo(
        depth: Int,
        unreadable: Boolean = false,
    ): AccessibilityNodeInfo {
        val delete = button("删除", box)
        if (unreadable) delete.viewIdResourceName = UNREADABLE
        var top = delete
        repeat(depth - 1) { top = node("android.widget.FrameLayout", box) { isVisibleToUser = false }.with(top) }
        return corner(top)
    }

    @Test
    fun aButtonAtTheDepthLimitIsTappedAndAPointWhereOneLiesJustDeeperGetsNoTouch() =
        runTest {
            // Just deeper, neither screen shows the "删除": the policy judged an empty point.
            val deeper = mainPort(FakeHost(mapOf(0 to listOf(window(chainTo(ScreenReader.MAX_DEPTH + 1))))))
            assertFalse(deeper.snapshot(SnapshotOptions(detail = SnapshotDetail.FULL)).elements.any { it.name == "删除" })

            val seen = listOf(ScreenReader.MAX_DEPTH, ScreenReader.MAX_DEPTH + 1).map { tap(point) { chainTo(it) } }

            assertEquals(listOf(List(2) { made }, List(2) { covered }), seen)
        }

    @Test
    fun aPointOverAChildTheReadCouldNotGetGetsNoTouchWhereverItsParentLies() =
        runTest {
            // The parent away from the point: the point is empty at both details. The parent over
            // it: at FULL the parent is judged there in its stead, of unreliable identity.
            val apart = tap(point) { chainTo(1, unreadable = true) }
            val over =
                tap(Target.Point(500, 300)) {
                    node("android.widget.FrameLayout", GEOMETRY.pixels).with(
                        node("android.widget.TextView", Rect(100, 100, 900, 170)) { text = "设置" },
                        node("android.widget.FrameLayout", Rect(0, 400, 1000, 1200)).with(
                            button("删除", Rect(200, 550, 800, 650)).also { it.viewIdResourceName = UNREADABLE },
                        ),
                    )
                }

            assertEquals(listOf(List(2) { covered }, listOf(covered, moved)), listOf(apart, over))
        }

    /**
     * A page with a list whose second row the read could not finish: its "删除" at the end of a
     * chain deeper than the read goes, or a child it cannot read. The first row is whole, a
     * "设置" lies below the list; the row is [clickable] or not.
     */
    private fun orders(
        unreadable: Boolean,
        clickable: Boolean = false,
    ): AccessibilityNodeInfo {
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 200, 1000, 1600)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            }
        val first =
            node("android.widget.FrameLayout", Rect(0, 200, 1000, 400)).with(
                node("android.widget.TextView", Rect(20, 250, 600, 350)) { text = "订单 1001" },
                button("删除", Rect(700, 250, 950, 350), viewId = "del1"),
            )
        val lost =
            if (unreadable) {
                button("删除", Rect(700, 450, 950, 550)).also { it.viewIdResourceName = UNREADABLE }
            } else {
                var top = button("删除", Rect(700, 450, 950, 550), viewId = "del2")
                repeat(ScreenReader.MAX_DEPTH + 10) {
                    top = node("android.widget.FrameLayout", Rect(650, 420, 1000, 580)).with(top)
                }
                top
            }
        val second =
            node("android.widget.FrameLayout", Rect(0, 400, 1000, 600)) { isClickable = clickable }.with(
                node("android.widget.TextView", Rect(20, 450, 600, 550)) { text = "订单 1002" },
                lost,
            )
        return node("android.widget.FrameLayout", GEOMETRY.pixels).with(
            node("android.widget.TextView", Rect(20, 20, 600, 120)) { text = "Orders" },
            list.with(first, second),
            button("设置", Rect(100, 1700, 900, 1900), viewId = "settings"),
        )
    }

    @Test
    fun inAWindowWithAListRowTheReadCouldNotFinishNoGestureIsMade() =
        runTest {
            // The first row's "删除" and the "设置" are taken by the pairing, yet the lost "删除"
            // may take a touch anywhere in the window; at the lost one, FULL judges the row too, of
            // unreliable identity (MOVED); below the list nothing is there.
            val firstDelete = Target.Point(825, 150)
            val settings = Target.Point(500, 900)
            val lostDelete = Target.Point(825, 250)
            val belowList = Target.Point(500, 825)
            for (unreadable in listOf(false, true)) {
                val seen = listOf(firstDelete, settings, lostDelete, belowList).map { tap(it) { orders(unreadable) } }

                assertEquals(
                    "unreadable=$unreadable",
                    listOf(List(2) { covered }, List(2) { covered }, listOf(covered, moved), List(2) { covered }),
                    seen,
                )
            }
        }

    @Test
    fun aClickableRowTheReadCouldNotFinishAtThePointIsNotTapped() =
        runTest {
            // The row takes the touch where its lost "删除" lies; what it lost makes its identity
            // unreliable, so the pairing never takes it for the planned one.
            for (unreadable in listOf(false, true)) {
                assertEquals(
                    "unreadable=$unreadable",
                    List(2) { moved },
                    tap(Target.Point(825, 250)) { orders(unreadable, clickable = true) },
                )
            }
        }

    /**
     * A list of one clickable row holding a strip (a list too) whose second item, at the end of a
     * chain deeper than the read goes or a child it cannot read, the read could not get. The strip
     * keeps the row whole: the pairing tells the row apart.
     */
    private fun feed(unreadable: Boolean): AccessibilityNodeInfo {
        val strip =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 400, 1000, 600)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(1, -1, false)
            }
        val lost =
            if (unreadable) {
                button("删除", Rect(600, 420, 950, 580)).also { it.viewIdResourceName = UNREADABLE }
            } else {
                var top = button("删除", Rect(600, 420, 950, 580), viewId = "del")
                repeat(ScreenReader.MAX_DEPTH + 10) {
                    top = node("android.widget.FrameLayout", Rect(600, 420, 950, 580)).with(top)
                }
                top
            }
        val row =
            node("android.widget.FrameLayout", Rect(0, 200, 1000, 600)) { isClickable = true }.with(
                node("android.widget.TextView", Rect(20, 220, 600, 380)) { text = "推荐" },
                strip.with(button("收藏", Rect(0, 420, 500, 580), viewId = "fav"), lost),
            )
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 200, 1000, 1600)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            }
        return node("android.widget.FrameLayout", GEOMETRY.pixels).with(
            node("android.widget.TextView", Rect(20, 20, 600, 120)) { text = "Feed" },
            list.with(row),
        )
    }

    @Test
    fun aRowThatTakesTheTouchOverAnItemTheReadCouldNotGetIsNotTapped() =
        runTest {
            // Only the row takes the touch at the lost "删除" on the read; the touch may well reach
            // the "删除", deeper.
            for (unreadable in listOf(false, true)) {
                assertEquals(
                    "unreadable=$unreadable",
                    List(2) { covered },
                    tap(Target.Point(775, 250)) { feed(unreadable) },
                )
            }
        }

    @Test
    fun anEmptyPointOfAWindowTheNodeBudgetJustSufficedForIsTapped() =
        runTest {
            // The window's nodes are exactly the budget: none was left unvisited.
            val texts = { Array(ScreenReader.MAX_NODES - 2) { node("android.widget.TextView", Rect(0, 0, 450, 140)) } }

            assertEquals(List(2) { made }, tap(point) { corner(*texts()) })
        }

    @Test
    fun aWindowReadInPartOnAnotherDisplayLeavesAnEmptyPointOfThisOneTapped() =
        runTest {
            // Display 7 has a window of the same id read in part; it is read before each tap.
            val other = window(chainTo(ScreenReader.MAX_DEPTH + 1), displayId = 7)
            val seen =
                SnapshotDetail.entries.map { detail ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.windows = mapOf(0 to listOf(window(corner())), 7 to listOf(other))
                    assertEquals(setOf(1), ScreenReader.read(host.windowsOn(7), GEOMETRY, OWN).partial)
                    val shot = port.snapshot(SnapshotOptions(detail = detail))
                    assertEquals(setOf(1), ScreenReader.read(host.windowsOn(7), GEOMETRY, OWN).partial)
                    port.act(UiAction.Tap(point), shot.id, shot.id).status to host.gestures.size
                }

            assertEquals(List(2) { made }, seen)
        }

    /**
     * Plans on [windows] at each detail, reads them again and makes the tap [target] picks on the
     * plan, a long press when [long]: the status and the strokes made, for each detail.
     */
    private suspend fun TestScope.tapOn(
        windows: () -> List<AccessibilityWindowInfo>,
        long: Boolean = false,
        target: (ScreenSnapshot) -> Target,
    ): List<Pair<ActionOutcome.Status, Int>> =
        SnapshotDetail.entries.map { detail ->
            host.gestures.clear()
            val port = mainPort(host)
            host.windows = mapOf(0 to windows())
            val shot = port.snapshot(SnapshotOptions(detail = detail))
            host.windows = mapOf(0 to windows())
            port.act(UiAction.Tap(target(shot), long), shot.id, shot.id).status to host.gestures.size
        }

    /**
     * A "删除" at [at] the read misses: one it cannot read, or one at the end of a chain on
     * [chainBox] deeper than the read goes.
     */
    private fun missed(
        unreadable: Boolean,
        at: Rect,
        chainBox: Rect = at,
    ): AccessibilityNodeInfo {
        if (unreadable) return button("删除", at).also { it.viewIdResourceName = UNREADABLE }
        var top = button("删除", at, viewId = "del")
        repeat(ScreenReader.MAX_DEPTH + 5) { top = node("android.view.View", chainBox).with(top) }
        return top
    }

    private fun list(
        bounds: Rect,
        vararg rows: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo =
        node("androidx.recyclerview.widget.RecyclerView", bounds) {
            isScrollable = true
            collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
        }.with(*rows)

    private fun group(
        bounds: Rect,
        vararg children: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo = node("android.widget.FrameLayout", bounds).with(*children)

    private val rowCorner = Rect(20, 20, 400, 180)

    /**
     * A page holding [saved] on [box], then a list over the display of one row in the top-left
     * corner, away from [point], holding a "删除" on [box] the read misses ([missed]), drawn after
     * [saved] and so over it; then [extra]. The list keeps what the read lost to its row: [saved]
     * is of reliable identity, and paired.
     */
    private fun siblingPage(
        unreadable: Boolean,
        saved: AccessibilityNodeInfo = button("保存", box, viewId = "save"),
        vararg extra: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo {
        val row = group(rowCorner, node("android.widget.TextView", rowCorner) { text = "Row" }, missed(unreadable, box))
        return group(GEOMETRY.pixels, saved, list(GEOMETRY.pixels, row), *extra)
    }

    @Test
    fun aButtonTheReadGotUnderAMissedNodeOfAnotherBranchGetsNoGesture() =
        runTest {
            for (unreadable in listOf(false, true)) {
                val seen = tapOn({ listOf(window(siblingPage(unreadable))) }) { point }

                assertEquals("unreadable=$unreadable", List(2) { covered }, seen)
            }
        }

    @Test
    fun aChildTheReadCouldNotGetIsTakenToLieAnywhereInItsWindow() =
        runTest {
            // Its parent, the row, lies away from the point; laid out as views, the "删除" drawn
            // over the "保存" takes the touch made there.
            val pixel = GEOMETRY.toPixel(point)
            assertFalse(rowCorner.contains(pixel.x.toInt(), pixel.y.toInt()))
            assertEquals(listOf("删除"), downsAt(pixel, "保存", "删除"))

            assertEquals(List(2) { covered }, tapOn({ listOf(window(siblingPage(unreadable = true))) }) { point })
        }

    @Test
    fun aRefPressedAtItsCenterOverAMissedNodeGetsNoGesture() =
        runTest {
            // The "标签" takes no click, nor does anything above it: it is pressed at its center.
            for (unreadable in listOf(false, true)) {
                val page = {
                    val label = node("android.widget.TextView", box) { text = "标签" }
                    listOf(window(siblingPage(unreadable, button("保存", box, viewId = "save"), label)))
                }

                assertEquals(
                    "unreadable=$unreadable",
                    List(2) { covered },
                    tapOn(page) { shot -> Target.Ref(shot.elements.single { it.name == "标签" }.ref) },
                )
            }
        }

    @Test
    fun aMissedChildOutsideItsVirtualParentGetsNoGestureAtItsPlace() =
        runTest {
            // The parent the read got lies away from the point; its host, a row, holds both.
            val parentBox = Rect(0, 800, 300, 850)
            for (unreadable in listOf(false, true)) {
                val page = {
                    val lost = missed(unreadable, box, chainBox = parentBox)
                    val parent = node("android.view.View", parentBox).with(lost)
                    val rows = list(GEOMETRY.pixels, group(Rect(0, 800, 1000, 1200), parent))
                    listOf(window(group(GEOMETRY.pixels, button("保存", box, viewId = "save"), rows)))
                }

                assertEquals("unreadable=$unreadable", List(2) { covered }, tapOn(page) { point })
            }
        }

    @Test
    fun aButtonTheReadGotPressedByItsRefIsStillClicked() =
        runTest {
            for (unreadable in listOf(false, true)) {
                val saved = button("保存", box, viewId = "save")
                val page = siblingPage(unreadable, saved)

                val seen =
                    tapOn({ listOf(window(page)) }) { shot -> Target.Ref(shot.elements.single { it.name == "保存" }.ref) }

                assertEquals("unreadable=$unreadable", List(2) { ActionOutcome.Status.Ok to 0 }, seen)
                assertEquals(List(2) { AccessibilityNodeInfo.ACTION_CLICK }, saved.log.ids)
            }
        }

    @Test
    fun aButtonTheReadGotLongPressedByItsRefIsATouchAtItsCenterAndGetsNone() =
        runTest {
            // The button takes only clicks: nothing takes the long press, so it is a touch at its center.
            for (unreadable in listOf(false, true)) {
                val saved = button("保存", box, viewId = "save")
                val page = siblingPage(unreadable, saved)

                val seen =
                    tapOn({ listOf(window(page)) }, long = true) { shot ->
                        Target.Ref(shot.elements.single { it.name == "保存" }.ref)
                    }

                assertEquals("unreadable=$unreadable", List(2) { covered }, seen)
                assertEquals(emptyList<Int>(), saved.log.ids)
            }
        }

    @Test
    fun aWholeWindowOverOneReadInPartIsTappedWhereItTakesTheTouch() =
        runTest {
            // Below, a clickable holder lies at the point, a node it holds missed away from it.
            for (unreadable in listOf(false, true)) {
                val windows = {
                    val upper = window(group(GEOMETRY.pixels, button("上层", box, viewId = "upper")), id = 4, layer = 2)
                    shadowOf(upper).setBoundsInScreen(Rect(0, 0, 1000, 1040))
                    val lost = missed(unreadable, Rect(50, 1300, 200, 1400))
                    val row = group(box, node("android.widget.TextView", box) { text = "Caption" }, lost)
                    val holder =
                        group(box, list(GEOMETRY.pixels, row)).also {
                            it.isClickable = true
                            it.contentDescription = "Holder"
                        }
                    val lower = window(group(GEOMETRY.pixels, list(GEOMETRY.pixels, holder)), id = 8)
                    shadowOf(lower).setBoundsInScreen(Rect(0, 1040, 1000, 2000))
                    listOf(upper, lower)
                }

                assertEquals("unreadable=$unreadable", List(2) { made }, tapOn(windows) { point })
            }
        }

    private fun text(
        name: String,
        bounds: Rect,
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = name }

    private fun readOf(vararg windows: AccessibilityWindowInfo): TreeRead {
        host.windows = mapOf(0 to windows.toList())
        return ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
    }

    @Test
    fun theNodeBudgetRunningOutMarksTheWindowItRanOutInAndEachAfterAsReadInPart() {
        // Window 3 spends all of the budget but one node; window 4 runs out of it, window 5 gets none.
        val spending = group(rowCorner, *Array(ScreenReader.MAX_NODES - 2) { text("Item", rowCorner) })
        val late = group(GEOMETRY.pixels, button("保存", box))

        val ranOut = readOf(window(spending, id = 3, layer = 3), window(late, id = 4, layer = 2), window(late, id = 5))
        val filled = readOf(window(spending, id = 3, layer = 3), window(group(GEOMETRY.pixels), id = 4))

        assertEquals(listOf(setOf(4, 5), emptySet()), listOf(ranOut.partial, filled.partial))
    }

    @Test
    fun aMissInOneWindowLeavesTheWindowReadAfterItAndTheNextReadWhole() {
        for (unreadable in listOf(false, true)) {
            val row = group(rowCorner, text("Row", rowCorner), missed(unreadable, box))
            val other = group(GEOMETRY.pixels, button("Other", box))

            val page = group(GEOMETRY.pixels, list(rowCorner, row), button("保存", box))
            val first = readOf(window(page, id = 4, layer = 2), window(other, id = 8))
            val next = readOf(window(other, id = 4, layer = 2), window(other, id = 8))

            assertEquals("unreadable=$unreadable", listOf(setOf(4), emptySet()), listOf(first.partial, next.partial))
        }
    }

    @Test
    fun anEmptyPointOfAWholeWindowBelowOneReadInPartIsTapped() =
        runTest {
            // The window read in part takes touches over the top half of the display only.
            for (unreadable in listOf(false, true)) {
                val windows = {
                    val half = Rect(0, 0, 1000, 1000)
                    val lost = missed(unreadable, Rect(100, 300, 900, 500))
                    val upper = window(group(half, text("顶部", Rect(100, 100, 900, 200)), lost), id = 2, layer = 5)
                    shadowOf(upper).setBoundsInScreen(half)
                    val lower = group(GEOMETRY.pixels, text("底部", Rect(100, 1700, 900, 1800)))
                    listOf(upper, window(lower, id = 1, layer = 1))
                }

                assertEquals("unreadable=$unreadable", List(2) { made }, tapOn(windows) { Target.Point(500, 700) })
            }
        }

    @Test
    fun aTouchTakenByAWholeButtonFirstAndARowWithAMissAfterGetsNoGesture() =
        runTest {
            // The "详情" comes first in reading order; the clickable row after it holds a strip one
            // item of which the read missed.
            for (unreadable in listOf(false, true)) {
                val windows = {
                    val strip =
                        node("androidx.recyclerview.widget.RecyclerView", Rect(0, 500, 1000, 600)) {
                            isScrollable = true
                            collectionInfo = AccessibilityNodeInfo.CollectionInfo(1, -1, false)
                        }.with(button("收藏", Rect(0, 500, 400, 600), viewId = "fav"))
                    strip.with(missed(unreadable, Rect(600, 500, 1000, 600)))
                    val row =
                        node("android.widget.FrameLayout", Rect(0, 200, 1000, 600)) { isClickable = true }
                            .with(text("推荐", Rect(20, 220, 600, 300)), strip)
                    val details = button("详情", Rect(700, 250, 950, 350), viewId = "det")
                    val feed = list(Rect(0, 200, 1000, 1600), row)
                    listOf(window(group(GEOMETRY.pixels, details, text("Feed", Rect(20, 20, 600, 120)), feed)))
                }

                assertEquals("unreadable=$unreadable", List(2) { covered }, tapOn(windows) { Target.Point(825, 150) })
            }
        }

    /**
     * Who gets the down of a touch at [pixel] among views named [names], laid out on [box] in this
     * order, each drawn over the one before, as the platform dispatches it.
     */
    private fun downsAt(
        pixel: PixelPoint,
        vararg names: String,
    ): List<String> {
        val root = FrameLayout(ApplicationProvider.getApplicationContext())
        val downs = ArrayList<String>()
        for (name in names) {
            val view = Button(root.context)
            view.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) downs += name
                true
            }
            val params = FrameLayout.LayoutParams(box.width(), box.height())
            params.leftMargin = box.left
            params.topMargin = box.top
            root.addView(view, params)
        }
        val exact = { size: Int -> View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY) }
        root.measure(exact(GEOMETRY.width), exact(GEOMETRY.height))
        root.layout(0, 0, GEOMETRY.width, GEOMETRY.height)
        val down = MotionEvent.obtain(1, 1, MotionEvent.ACTION_DOWN, pixel.x, pixel.y, 0)
        root.dispatchTouchEvent(down)
        down.recycle()
        return downs
    }
}
