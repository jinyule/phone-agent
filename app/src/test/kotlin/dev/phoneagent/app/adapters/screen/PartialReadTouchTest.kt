package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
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
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A tap at a point where nothing takes the touch, on a window the read got only in part (a node
 * deeper than [ScreenReader.MAX_DEPTH], or a child the read could not get): what takes the touch
 * there may be the node the read missed, so the tap is not made (COVERED), whatever is judged at
 * that point in its stead; so is one where an element that takes the touch has a node the read
 * missed below it, which the touch may reach. Where another element of reliable identity takes the
 * touch, the tap is checked as on any window; one of unreliable identity is refused by the pairing
 * (MOVED). Each cell gives the outcome at [SnapshotDetail.BRIEF], then at [SnapshotDetail.FULL].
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
    fun inAWindowWithAListRowTheReadCouldNotFinishOnlyTheButtonsItReadWholeAreTapped() =
        runTest {
            // The first row's "删除" and the "设置" are taken by the pairing; at the second row's
            // "删除", only the list is judged at BRIEF (no touch, COVERED), at FULL the row too, of
            // unreliable identity (MOVED); below the list nothing is there.
            val firstDelete = Target.Point(825, 150)
            val settings = Target.Point(500, 900)
            val lostDelete = Target.Point(825, 250)
            val belowList = Target.Point(500, 825)
            for (unreadable in listOf(false, true)) {
                val seen = listOf(firstDelete, settings, lostDelete, belowList).map { tap(it) { orders(unreadable) } }

                assertEquals(
                    "unreadable=$unreadable",
                    listOf(List(2) { made }, List(2) { made }, listOf(covered, moved), List(2) { covered }),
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
}
