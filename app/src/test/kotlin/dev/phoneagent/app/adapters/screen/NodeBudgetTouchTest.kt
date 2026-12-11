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
 * A tap at a point on a window some node of which the read's node budget ([ScreenReader.MAX_NODES])
 * left unvisited is not made (COVERED): what the touch reaches there may be what the policy never
 * saw. Another app's window over the left half of the display, read first, holds many nodes; the
 * app's window below holds a "删除" at the point, on the right half. The budget runs out before
 * the app's window, or inside it; a window it just sufficed for is read as any other, and so is one
 * read before the window it ran out in.
 */
@RunWith(AndroidJUnit4::class)
class NodeBudgetTouchTest {
    private val host = FakeHost()

    /** On the "删除", (750, 500), made at the pixel (750, 1001). */
    private val point = Target.Point(750, 500)

    private val covered = ActionOutcome.Status.StaleRef(StaleReason.COVERED) to 0
    private val made = ActionOutcome.Status.Ok to 1

    /**
     * Another app's window over the left half, holding [count] alike texts under its root; at
     * [layer] 5 it is over the app's window and read first, at 0 under it and read after.
     */
    private fun heavy(
        count: Int,
        layer: Int = 5,
    ): AccessibilityWindowInfo {
        val area = Rect(0, 0, 500, 2000)
        val root = node("android.widget.FrameLayout", area, OTHER)
        repeat(count) { root.with(node("android.widget.TextView", Rect(0, 0, 500, 100), OTHER) { text = "Item" }) }
        return window(root, id = 4, layer = layer).also { shadowOf(it).setBoundsInScreen(area) }
    }

    private fun delete(): AccessibilityNodeInfo = button("删除", Rect(600, 900, 900, 1100))

    /**
     * Shows [nodes] in the app's window with [heavy] of [count] at [layer], plans a tap at [point]
     * read at each detail, and taps there on the same windows: the status and the strokes made.
     */
    private suspend fun TestScope.tap(
        count: Int,
        vararg nodes: () -> AccessibilityNodeInfo,
        layer: Int = 5,
    ): List<Pair<ActionOutcome.Status, Int>> =
        SnapshotDetail.entries.map { detail ->
            host.gestures.clear()
            val port = mainPort(host)
            host.show(*nodes.map { it() }.toTypedArray(), extra = listOf(heavy(count, layer)))
            val shot = port.snapshot(SnapshotOptions(detail = detail))
            host.show(*nodes.map { it() }.toTypedArray(), extra = listOf(heavy(count, layer)))

            port.act(UiAction.Tap(point), shot.id, shot.id).status to host.gestures.size
        }

    @Test
    fun aWindowTheNodeBudgetRanOutBeforeGetsNoTouch() =
        runTest {
            // The window over the left half takes the whole budget; not a node of the app's window
            // is visited, though its root can be read.
            assertEquals(List(2) { covered }, tap(ScreenReader.MAX_NODES + 100, ::delete))
        }

    @Test
    fun aWindowTheNodeBudgetRanOutInGetsNoTouchAndOneItJustSufficedForIsTouched() =
        runTest {
            // A text holds the point, the "删除" over it. The app's window has three nodes (its
            // root, the text, the button), the other app's one more than its texts: with the texts
            // leaving four of the budget, every node is visited; with one more text, the budget
            // runs out in the app's window, the text read and the button not.
            val text = { node("android.widget.TextView", Rect(500, 800, 1000, 1200)) { text = "账户设置" } }
            val seen = listOf(4, 3).map { left -> tap(ScreenReader.MAX_NODES - left, text, ::delete) }

            assertEquals(listOf(List(2) { made }, List(2) { covered }), seen)
        }

    @Test
    fun aWindowReadBeforeTheNodeBudgetRanOutIsTouched() =
        runTest {
            // The other app's window under the app's one is read after it and takes the rest of the
            // budget; every node of the app's window was visited.
            assertEquals(List(2) { made }, tap(ScreenReader.MAX_NODES + 100, ::delete, layer = 0))
        }

    private companion object {
        const val OTHER = "com.example.other"
    }
}
