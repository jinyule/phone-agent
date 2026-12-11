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
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Where nothing at a point says it takes a touch, the policy judges the smallest element there,
 * by what it and the names inside it say; a view may take the touch without saying so (a touch
 * listener, a Compose pointer input, a WebView). A tap there goes ahead only when that element is
 * the same one, saying the same, as on the screen the tap was planned on.
 */
@RunWith(AndroidJUnit4::class)
class UnmarkedTouchTest {
    private val host = FakeHost()

    /** The point (500, 250), made at the pixel (500, 501). */
    private val point = Target.Point(500, 250)

    private val welcome = { node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" } }

    /**
     * Plans a tap at [point] on what [planned] shows, read at [detail], shows [acted] and taps: the
     * status and how many gestures.
     */
    private suspend fun TestScope.tap(
        planned: () -> AccessibilityNodeInfo,
        acted: () -> AccessibilityNodeInfo,
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
    ): Pair<ActionOutcome.Status, Int> {
        host.gestures.clear()
        val port = mainPort(host)
        host.show(welcome())
        port.snapshot()
        host.show(planned())
        val shot = port.snapshot(SnapshotOptions(detail = detail))
        host.show(acted())

        return port.act(UiAction.Tap(point), shot.id, shot.id).status to host.gestures.size
    }

    private fun text(
        said: String,
        bounds: Rect = Rect(300, 450, 700, 550),
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    private fun field(value: String): AccessibilityNodeInfo =
        node("android.widget.EditText", Rect(300, 450, 700, 550)) {
            text = value
            isEditable = true
            viewIdResourceName = "$APP:id/amount"
        }

    /** A box around the point with no name of its own, holding [inside]. */
    private fun box(vararg inside: AccessibilityNodeInfo): AccessibilityNodeInfo =
        node(
            "android.widget.FrameLayout",
            Rect(200, 400, 800, 600),
        ) { viewIdResourceName = "$APP:id/box" }.with(*inside)

    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0
    private val made = ActionOutcome.Status.Ok to 1

    @Test
    fun aTapIsStaleWhenTheTextThereSaysSomethingElse() =
        runTest {
            assertEquals(moved, tap({ text("Cancel") }, { text("Pay now") }))
        }

    @Test
    fun aTapIsStaleWhenTheFieldThereHoldsAnotherValue() =
        runTest {
            assertEquals(moved, tap({ field("5") }, { field("500") }))
        }

    @Test
    fun aTapGoesAheadWhenTheFieldThereKeepsItsValue() =
        runTest {
            assertEquals(made, tap({ field("5") }, { field("5") }))
        }

    @Test
    fun aTapIsStaleWhenANameInsideTheBoxThereChanged() =
        runTest {
            // The point is on the box, off the text inside it, which the policy reads as the box's.
            // The box is shown in full detail only; in brief the policy finds nothing there.
            val below = Rect(300, 560, 700, 590)
            val seen =
                listOf(SnapshotDetail.FULL, SnapshotDetail.BRIEF).map { detail ->
                    tap({ box(text("Cancel", below)) }, { box(text("Pay now", below)) }, detail)
                }
            assertEquals(listOf(moved, made), seen)
        }

    @Test
    fun aTapIsStaleWhenANameInAListInsideTheBoxThereChanged() =
        runTest {
            // As above, with the text in a row of a list in the box, away from the box's center:
            // its name is its row's and not the window's, so the box keeps its ref, and the policy
            // still reads the name as the box's.
            val below = Rect(300, 560, 700, 590)

            fun list(said: String): AccessibilityNodeInfo =
                node("androidx.recyclerview.widget.RecyclerView", Rect(300, 555, 700, 595)) {
                    viewIdResourceName = "$APP:id/list"
                }.with(text(said, below))
            val seen =
                listOf(SnapshotDetail.FULL, SnapshotDetail.BRIEF).map { detail ->
                    tap({ box(list("Cancel")) }, { box(list("Pay now")) }, detail)
                }
            assertEquals(listOf(moved, made), seen)
        }

    @Test
    fun aTapGoesAheadWhenOnlyAControlInsideTheBoxAwayFromItsCenterChanged() =
        runTest {
            // A control inside the box not over its center is not read as the box's: the policy
            // judges it apart, and the touch does not reach it. It is a row of a list in the box, so
            // that its name is its row's and not the window's: the box keeps its ref.
            fun list(said: String): AccessibilityNodeInfo {
                val control =
                    node("android.widget.Button", Rect(210, 410, 290, 440)) {
                        text = said
                        isClickable = true
                    }
                return node("androidx.recyclerview.widget.RecyclerView", Rect(200, 400, 800, 450)) {
                    viewIdResourceName = "$APP:id/list"
                }.with(control)
            }
            assertEquals(made, tap({ box(list("Cancel")) }, { box(list("Pay now")) }, SnapshotDetail.FULL))
        }
}
