package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

private const val OTHER_APP = "com.example.other"
private const val KEYBOARD_APP = "com.example.keyboard"

/**
 * A screen shown when a press is planned ([planned]) and the one shown when it is made ([acted]);
 * [long] for a long press.
 */
private class PointCase(
    val name: String,
    val long: Boolean,
    val planned: () -> Unit,
    val acted: () -> Unit,
)

/**
 * A touch at a point goes ahead only when what would take it there is what the screen it was
 * planned on, and the one the policy judged it on, show there: the innermost elements at the point
 * that take a touch of its kind (short: clickable; long: clickable or long-clickable; not
 * disabled), told by the pairing, and the top-most window at the point. Else it is stale (MOVED)
 * and nothing is touched; a screen the port has forgotten makes it FORGOTTEN. A touch that would
 * land on the soft keyboard is never made (KEYBOARD). This holds for a press by ref that no element
 * on the way up takes, pressed as a gesture at the element's center, and for a tap at a point.
 */
@RunWith(AndroidJUnit4::class)
class PointCheckTest {
    private val host = FakeHost()

    /**
     * About the label's center, (500, 250) in 0–999 coordinates, made at the pixel (500, 501); a
     * press by ref is made at the label's center cell, (499, 249), on the pixel (499, 499).
     */
    private val center = Target.Point(500, 250)
    private val aroundCenter = Rect(450, 480, 550, 520)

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

    /** A view with no text of its own at [bounds], set up by [setup]. */
    private fun badge(
        bounds: Rect = aroundCenter,
        setup: AccessibilityNodeInfo.() -> Unit,
    ): AccessibilityNodeInfo =
        node("android.widget.ImageView", bounds) {
            viewIdResourceName = "$APP:id/badge"
            setup()
        }

    private fun payNow(bounds: Rect): AccessibilityNodeInfo =
        node("android.widget.TextView", bounds) { text = "Pay now" }

    /** A clickable view at the point, around [inner], disabled unless [enabled]. */
    private fun frame(
        enabled: Boolean,
        inner: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo =
        node("android.widget.FrameLayout", Rect(420, 470, 580, 530)) {
            viewIdResourceName = "$APP:id/frame"
            isClickable = true
            isEnabled = enabled
        }.with(inner)

    /** The soft keyboard from pixel row [top] down, with a key over the point when it reaches it. */
    private fun keyboard(top: Int = 400): AccessibilityWindowInfo {
        val bounds = Rect(0, top, 1000, 2000)
        val key =
            node("android.widget.Button", Rect(450, top + 80, 550, top + 120), KEYBOARD_APP) {
                text = "Send"
                isClickable = true
            }
        val keys = node("android.widget.FrameLayout", bounds, KEYBOARD_APP).with(key)
        val type = AccessibilityWindowInfo.TYPE_INPUT_METHOD
        return window(keys, id = 3, layer = 3, type = type).also { shadowOf(it).setBoundsInScreen(bounds) }
    }

    /** Another app's window over the whole display, holding [content]. */
    private fun popup(vararg content: AccessibilityNodeInfo): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER_APP).with(*content), id = 2, layer = 2)

    /** Another app's window along the top of the display, away from the point. */
    private fun banner(): AccessibilityWindowInfo {
        val bounds = Rect(0, 0, 1000, 150)
        return window(node("android.widget.FrameLayout", bounds, OTHER_APP), id = 4, layer = 3).also {
            shadowOf(it).setBoundsInScreen(bounds)
        }
    }

    private val plain = { host.show(row()) }

    /** Changes after which something else at the point would take the touch. */
    private val moved =
        listOf(
            PointCase("a control comes up at the point", long = false, plain) {
                host.show(row(badge { isClickable = true }))
            },
            PointCase("another app's window with a button over the point", long = false, plain) {
                host.show(row(), extra = listOf(popup(button("OK", aroundCenter, pkg = OTHER_APP))))
            },
            PointCase("another app's window over the point that takes nothing there", long = false, plain) {
                host.show(row(), extra = listOf(popup()))
            },
            PointCase(
                "the control at the point is enabled",
                long = false,
                planned = {
                    host.show(
                        row(
                            badge {
                                isClickable = true
                                isEnabled = false
                            },
                        ),
                    )
                },
                acted = { host.show(row(badge { isClickable = true })) },
            ),
            PointCase("a control that takes long clicks only comes up at the point", long = true, plain) {
                host.show(row(badge { isLongClickable = true }))
            },
            PointCase(
                "a text that takes no click moves to the point",
                long = false,
                // Shown before and after, it leaves the label's ref as it was.
                planned = { host.show(row(payNow(Rect(850, 450, 950, 550)))) },
                acted = { host.show(row(payNow(aroundCenter))) },
            ),
            PointCase(
                "a control whose right edge is at the point is gone",
                long = false,
                // Pixels 400–500 across: 0–999 cells 400–500, the point's cell its last.
                planned = { host.show(row(badge(Rect(400, 480, 501, 520)) { isClickable = true })) },
                acted = plain,
            ),
        )

    /** Changes after which what would take the touch at the point is what it was. */
    private val kept =
        listOf(
            PointCase("nothing changed", long = false, plain, plain),
            PointCase("a control comes up elsewhere", long = false, plain) {
                host.show(row(badge(Rect(0, 1500, 100, 1600)) { isClickable = true }))
            },
            PointCase("a control that takes long clicks only comes up around the point", long = false, plain) {
                // Larger than the label, which stays the smallest element there.
                host.show(row(badge(Rect(150, 420, 850, 580)) { isLongClickable = true }))
            },
            PointCase("the keyboard comes up away from the point", long = false, plain) {
                host.show(row(), extra = listOf(keyboard(top = 1400)))
            },
            PointCase("another app's window comes up away from the point", long = false, plain) {
                host.show(row(), extra = listOf(banner()))
            },
            PointCase(
                "a control around the point is disabled, the one inside it still takes clicks",
                long = false,
                planned = { host.show(row(frame(enabled = true, badge { isClickable = true }))) },
                acted = { host.show(row(frame(enabled = false, badge { isClickable = true }))) },
            ),
        )

    /**
     * Reads another screen first, so that the refs of the planned one are not the places of its
     * elements in a read. Then shows [case]'s planned screen and reads it, then, with [judged], that
     * screen and reads it as the one the policy judged the press on, then shows the acted one and
     * presses the label: by ref, or at its center by coordinates when [atPoint].
     */
    private suspend fun TestScope.press(
        case: PointCase,
        atPoint: Boolean,
        judged: (() -> Unit)? = null,
    ): ActionOutcome {
        val port = mainPort(host)
        host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
        port.snapshot()
        case.planned()
        val planned = port.snapshot()
        val allowed =
            judged?.let {
                it()
                port.snapshot().id
            }
        case.acted()
        host.gestures.clear()
        val target = if (atPoint) center else Target.Ref(planned.elements.single { it.resourceId == "label" }.ref)
        return port.act(UiAction.Tap(target, case.long), planned.id, allowed)
    }

    /** How [cases] went, pressed as [atPoint] says: each one's status and gestures. */
    private suspend fun TestScope.pressEach(
        cases: List<PointCase>,
        atPoint: Boolean,
        judged: (() -> Unit)? = null,
    ): List<String> =
        cases.map { case ->
            val outcome = press(case, atPoint, judged)
            "${case.name}: ${outcome.status}, gestures ${host.gestures.map { (_, strokes) -> strokes.single().points }}"
        }

    private fun pixelAt(atPoint: Boolean): PixelPoint = if (atPoint) PixelPoint(500f, 501f) else PixelPoint(499f, 499f)

    @Test
    fun aPressAtTheCenterIsStaleWhenSomethingElseThereWouldTakeIt() =
        runTest {
            val stale = ActionOutcome.Status.StaleRef(StaleReason.MOVED)

            val seen = pressEach(moved, atPoint = false)

            assertEquals(moved.map { "${it.name}: $stale, gestures []" }, seen)
        }

    @Test
    fun aTapAtAPointIsStaleWhenSomethingElseThereWouldTakeIt() =
        runTest {
            val stale = ActionOutcome.Status.StaleRef(StaleReason.MOVED)

            val seen = pressEach(moved, atPoint = true)

            assertEquals(moved.map { "${it.name}: $stale, gestures []" }, seen)
        }

    @Test
    fun aPressAtTheCenterGoesAheadWhenWhatWouldTakeItThereIsAsPlanned() =
        runTest {
            val seen = pressEach(kept, atPoint = false)

            assertEquals(kept.map { "${it.name}: Ok, gestures [[${pixelAt(false)}]]" }, seen)
        }

    @Test
    fun aTapAtAPointGoesAheadWhenWhatWouldTakeItThereIsAsPlanned() =
        runTest {
            val seen = pressEach(kept, atPoint = true)

            assertEquals(kept.map { "${it.name}: Ok, gestures [[${pixelAt(true)}]]" }, seen)
        }

    @Test
    fun aTouchIsCheckedAgainstTheScreenThePolicyJudgedToo() =
        runTest {
            // The policy judged S′, with another app's button over the point; the screen is back
            // to the planned one since.
            val overS = { host.show(row(), extra = listOf(popup(button("OK", aroundCenter, pkg = OTHER_APP)))) }
            val stale = ActionOutcome.Status.StaleRef(StaleReason.MOVED)
            val back = PointCase("back to the planned screen", long = false, plain, plain)

            val seen = listOf(false, true).flatMap { atPoint -> pressEach(listOf(back), atPoint, judged = overS) }

            assertEquals(List(2) { "${back.name}: $stale, gestures []" }, seen)
        }

    @Test
    fun theScreenThePolicyJudgedIsPairedWithTheReadByItsOwnPairing() =
        runTest {
            // A badge over the label's center keeps its ref from the planned screen to the judged
            // one, where a second badge alike comes up elsewhere; the read now has one badge, grown,
            // still over the center. The planned screen pairs it with its badge; the judged one
            // cannot tell which of its two it is, so what takes the touch differs there.
            val port = mainPort(host)
            host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
            port.snapshot()
            host.show(row(badge { isClickable = true }))
            val planned = port.snapshot()
            host.show(row(badge { isClickable = true }, badge(Rect(850, 450, 950, 550)) { isClickable = true }))
            val judged = port.snapshot()
            host.show(row(badge(Rect(440, 470, 560, 530)) { isClickable = true }))
            host.gestures.clear()
            val label = planned.elements.single { it.resourceId == "label" }.ref

            val outcome = port.act(UiAction.Tap(Target.Ref(label)), planned.id, judged.id)

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.MOVED), outcome.status)
            assertEquals(emptyList<Any>(), host.gestures)
        }

    @Test
    fun aTouchThatWouldLandOnTheKeyboardIsNotMade() =
        runTest {
            val overThePoint = { host.show(row(), extra = listOf(keyboard())) }
            val cases =
                listOf(
                    PointCase("the keyboard comes up over the point", long = false, plain, overThePoint),
                    PointCase("the keyboard was over the point when planned", long = false, overThePoint, overThePoint),
                )
            val stale = ActionOutcome.Status.StaleRef(StaleReason.KEYBOARD)

            val seen =
                listOf(
                    false,
                    true,
                ).flatMap { atPoint -> pressEach(cases, atPoint).map { "atPoint=$atPoint $it" } }

            val expected =
                listOf(false, true).flatMap { atPoint ->
                    cases.map { "atPoint=$atPoint ${it.name}: $stale, gestures []" }
                }
            assertEquals(expected, seen)
        }

    @Test
    fun aTapAtAPointPlannedOnAForgottenScreenIsStale() =
        runTest {
            host.show(row())
            val port = mainPort(host)
            val planned = port.snapshot()
            ShadowLog.clear()

            val forgottenPlan = port.act(UiAction.Tap(center), SnapshotId("s99"), judged = null)
            val forgottenJudged = port.act(UiAction.Tap(center), planned.id, SnapshotId("s99"))

            val stale = ActionOutcome.Status.StaleRef(StaleReason.FORGOTTEN)
            assertEquals(listOf(stale, stale), listOf(forgottenPlan.status, forgottenJudged.status))
            assertEquals(emptyList<Any>(), host.gestures)
            assertEquals(
                "the log names the point, and only the point, the screens and the reason",
                listOf(
                    "(500,250) planned on s99 is stale: FORGOTTEN",
                    "(500,250) planned on ${planned.id} (allowed on s99) is stale: FORGOTTEN",
                ),
                ShadowLog.getLogsForTag(AndroidScreen.TAG).map { it.msg },
            )
        }
}
