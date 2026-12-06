package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

private const val OTHER_APP = "com.example.other"

/**
 * The long-press time of a swipe on the main display under the default press rules, with no touch
 * slop known: the display's long-press time less the margin and a frame ([PressRules.presses]).
 */
private const val LONG_PRESS_AT_MS =
    PressRules.DEFAULT_LONG_PRESS_MS - PressRules.DEFAULT_LONG_PRESS_MARGIN_MS - PressRules.DEFAULT_GESTURE_FRAME_MS

/**
 * A swipe the policy judges as a press where it starts (it stays within the slop of what it went
 * down on, [PressRules.presses]) is checked as a tap there is ([PointCheck]): against the screen
 * it was planned on and the one it was judged on, and, just before it is made, the window at its
 * start ([PointCheck.lastLook]); as a long press too once it lasts the long-press time. A swipe that
 * moves off what it went down on is a swipe, made without those checks. Whether it presses is
 * asked of every screen it names that the port remembers and of the read the action begins with.
 */
@RunWith(AndroidJUnit4::class)
class SwipePressTest {
    private val host = FakeHost()

    /** Where the swipes start, inside the label and the badge: the pixel (480, 501). */
    private val start = Target.Point(480, 250)

    /** 40 cells to the right of [start], past the slop of it, still inside the label and the badge. */
    private val across = Target.Point(520, 250)

    /** Below [start], off the label and the badge. */
    private val below = Target.Point(480, 450)

    private val aroundStart = Rect(450, 480, 550, 520)

    private fun label(): AccessibilityNodeInfo =
        node("android.widget.TextView", Rect(200, 450, 800, 550)) {
            text = "Delete"
            viewIdResourceName = "$APP:id/label"
        }

    /** A row that takes no touch, holding the label and then [extra] nodes, which are on top. */
    private fun row(vararg extra: AccessibilityNodeInfo): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", Rect(0, 400, 1000, 600)) {
            viewIdResourceName = "$APP:id/row"
        }.with(label(), *extra)

    /** A text along the top of the display, away from the swipes. */
    private fun welcome(): AccessibilityNodeInfo =
        node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" }

    /** A view over the start that takes long presses only, disabled unless [enabled]. */
    private fun badge(enabled: Boolean = true): AccessibilityNodeInfo =
        node("android.widget.ImageView", aroundStart) {
            viewIdResourceName = "$APP:id/badge"
            isLongClickable = true
            isEnabled = enabled
        }

    /** Another app's window over the whole display, holding [content]. */
    private fun popup(vararg content: AccessibilityNodeInfo): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER_APP).with(*content), id = 2, layer = 2)

    /** Another app's button over the start. */
    private fun otherButton(): AccessibilityNodeInfo = button("OK", aroundStart, pkg = OTHER_APP)

    /** How the swipe went: its status and the gestures made. */
    private fun ActionOutcome.went(): Pair<ActionOutcome.Status, Int> = status to host.gestures.size

    private val made = ActionOutcome.Status.Ok to 1

    private fun stale(reason: StaleReason) = ActionOutcome.Status.StaleRef(reason) to 0

    @Test
    fun aSwipeThatMovesButStaysOnWhatItWentDownOnIsCheckedAsATap() =
        runTest {
            val port = mainPort(host)
            host.show(row())
            val planned = port.snapshot()
            host.show(row(), extra = listOf(popup(otherButton())))
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, across, 50), planned.id, planned.id)

            assertEquals(stale(StaleReason.MOVED), outcome.went())
        }

    @Test
    fun aSwipeThatMovesOffWhatItWentDownOnIsMadeAsASwipe() =
        runTest {
            val port = mainPort(host)
            host.show(row())
            val planned = port.snapshot()
            host.show(row(), extra = listOf(popup(otherButton())))
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, below, 300), planned.id, planned.id)

            assertEquals(made, outcome.went())
        }

    /**
     * 120 cells to the right of [start], on the button of [buttonRow]: the last move before the up
     * of a short swipe there, two thirds of the way, is past the slop of the button's name.
     */
    private val alongTheButton = Target.Point(600, 250)

    /**
     * A row holding a button that takes clicks unless it is disabled ([enabled]), under [start]
     * and [alongTheButton] and not [below], and on the button its name, a text that takes no
     * touch, under [start] only. Where nothing takes a touch, the name is what a touch at [start]
     * lands on.
     */
    private fun buttonRow(enabled: Boolean): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", Rect(0, 400, 1000, 600)) {
            viewIdResourceName = "$APP:id/row"
        }.with(
            node("android.widget.Button", Rect(200, 450, 800, 550)) {
                viewIdResourceName = "$APP:id/remove"
                isClickable = true
                isEnabled = enabled
            }.with(node("android.widget.TextView", Rect(460, 480, 490, 520)) { text = "Remove" }),
        )

    /**
     * How [swipe] went, planned and judged on the row with its button taking clicks, once the
     * button was disabled where it is: nothing on the display takes a touch at [start] then.
     */
    private suspend fun TestScope.onTheButtonDisabledSince(swipe: UiAction.Swipe): Pair<ActionOutcome.Status, Int> {
        val port = mainPort(host)
        host.show(buttonRow(enabled = true))
        val planned = port.snapshot()
        host.show(buttonRow(enabled = false))
        host.gestures.clear()
        return port.act(swipe, planned.id, planned.id).went()
    }

    @Test
    fun aSwipeThatStaysOnAButtonItWentDownOnIsCheckedAsATapOnIt() =
        runTest {
            // It presses the button on the screen it was planned on, and only there: the button
            // takes no touch now, so the swipe is checked and the touch would land elsewhere.
            assertEquals(stale(StaleReason.MOVED), onTheButtonDisabledSince(UiAction.Swipe(start, alongTheButton, 50)))
        }

    @Test
    fun aSwipeThatMovesOffAButtonItWentDownOnIsMadeAsASwipe() =
        runTest {
            assertEquals(made, onTheButtonDisabledSince(UiAction.Swipe(start, below, 300)))
        }

    @Test
    fun aSwipeLastingTheLongPressTimeIsCheckedAsALongPressToo() =
        runTest {
            val seen =
                listOf(LONG_PRESS_AT_MS - 1, LONG_PRESS_AT_MS).map { durationMs ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.show(row(badge()))
                    val planned = port.snapshot()
                    host.show(row(badge(enabled = false)))

                    port.act(UiAction.Swipe(start, across, durationMs.toLong()), planned.id, planned.id).went()
                }

            // Held shorter, it may only click: nothing there takes a click, then or now.
            assertEquals(listOf(made, stale(StaleReason.MOVED)), seen)
        }

    @Test
    fun aPressingSwipePlannedOnAForgottenScreenIsStale() =
        runTest {
            val port = mainPort(host)
            host.show(row())
            val planned = port.snapshot()
            repeat(ScreenTimings().snapshotsKept) { port.snapshot() }
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, across, 50), planned.id, judged = null)

            assertEquals(stale(StaleReason.FORGOTTEN), outcome.went())
        }

    @Test
    fun aSwipeJudgedOnAScreenThePortForgotIsStaleWhereverItPresses() =
        runTest {
            val seen =
                listOf(false, true).map { plannedOnIt ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.show(row(button("Remove", aroundStart, viewId = "remove")))
                    val judged = port.snapshot()
                    host.show(welcome())
                    repeat(ScreenTimings().snapshotsKept) { port.snapshot() }

                    // As the runtime passes a swipe, naming no screen but the one it was judged on;
                    // or planned on that one too.
                    val on = judged.id.takeIf { plannedOnIt }
                    port.act(UiAction.Swipe(start, across, 50), on, judged.id).went()
                }

            // The read shows nothing at the start: only the forgotten screen could tell it presses.
            assertEquals(listOf(stale(StaleReason.FORGOTTEN), stale(StaleReason.FORGOTTEN)), seen)
        }

    @Test
    fun aSwipeJudgedOnNoScreenIsMadeWhenTheReadShowsNothingItPresses() =
        runTest {
            val port = mainPort(host)
            host.show(row(button("Remove", aroundStart, viewId = "remove")))
            port.snapshot()
            host.show(welcome())
            repeat(ScreenTimings().snapshotsKept) { port.snapshot() }
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, across, 50), null, judged = null)

            assertEquals(made, outcome.went())
        }

    @Test
    fun aSwipeThatPressesOnlyOnTheScreenItWasPlannedOnIsChecked() =
        runTest {
            val port = mainPort(host)
            host.show(row())
            val planned = port.snapshot()
            host.show(welcome())
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, across, 50), planned.id, planned.id)

            assertEquals(stale(StaleReason.MOVED), outcome.went())
        }

    @Test
    fun aSwipeThatPressesOnlyOnTheScreenItWasJudgedOnIsChecked() =
        runTest {
            val port = mainPort(host)
            host.show(welcome())
            val planned = port.snapshot()
            host.show(row(button("Remove", aroundStart, viewId = "remove")))
            val judged = port.snapshot()
            host.show(welcome())
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, across, 50), planned.id, judged.id)

            assertEquals(stale(StaleReason.MOVED), outcome.went())
        }

    @Test
    fun aSwipeThatPressesOnlyOnTheReadItBeginsWithIsChecked() =
        runTest {
            val port = mainPort(host)
            host.show(welcome())
            val planned = port.snapshot()
            host.show(welcome(), extra = listOf(popup(otherButton())))
            host.gestures.clear()

            val outcome = port.act(UiAction.Swipe(start, across, 50), planned.id, planned.id)

            assertEquals(stale(StaleReason.MOVED), outcome.went())
        }

    @Test
    fun aWindowComingUpAfterTheCheckGetsNoPressingSwipe() =
        runTest {
            val seen =
                listOf(across, below).map { end ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.show(row())
                    val planned = port.snapshot()
                    // The first time the port watches for events, after the check.
                    host.onEvents = {
                        host.onEvents = {}
                        host.show(row(), extra = listOf(popup()))
                    }

                    port.act(UiAction.Swipe(start, end, 300), planned.id, planned.id).went()
                }

            // Moving off the label, it is a swipe, made whatever came up.
            assertEquals(listOf(stale(StaleReason.MOVED), made), seen)
        }
}
