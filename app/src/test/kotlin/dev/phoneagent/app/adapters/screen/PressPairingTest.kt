package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A press by ref is checked against the screen it was planned on and the one the policy judged it
 * on, each through the pairing that screen found the ref by: an element of the read is told for an
 * element of a screen by that screen's own refs, which may differ from the other screen's for the
 * same element.
 */
@RunWith(AndroidJUnit4::class)
class PressPairingTest {
    private val host = FakeHost()
    private val rowBox = Rect(100, 420, 900, 580)
    private val textBox = Rect(200, 450, 800, 550)

    /** Every node the screens were made of, to tell which one was acted on. */
    private val made = ArrayList<AccessibilityNodeInfo>()

    private fun layout(
        id: String,
        setup: AccessibilityNodeInfo.() -> Unit,
    ): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", rowBox) {
            viewIdResourceName = "$APP:id/$id"
            setup()
        }.also { made += it }

    private fun label(): AccessibilityNodeInfo =
        node("android.widget.TextView", textBox) {
            text = "Delete"
            viewIdResourceName = "$APP:id/label"
        }.also { made += it }

    /**
     * Plans a press on the label of [planned], reads [between] and then [judged] (the screen the
     * policy judged the press on), shows [judged] again and presses: the view ids acted on, with
     * the actions, and the status.
     */
    private suspend fun TestScope.press(
        planned: () -> AccessibilityNodeInfo,
        between: () -> AccessibilityNodeInfo,
        judged: () -> AccessibilityNodeInfo,
        check: (ScreenSnapshot, ScreenSnapshot) -> Unit = { _, _ -> },
    ): Pair<ActionOutcome.Status, List<Pair<String?, List<Int>>>> {
        val port = mainPort(host)
        host.show(button("Back", Rect(0, 100, 1000, 200)))
        port.snapshot()
        host.show(planned())
        val plannedShot = port.snapshot()
        host.show(between())
        port.snapshot()
        host.show(judged())
        val judgedShot = port.snapshot()
        check(plannedShot, judgedShot)
        made.clear()
        host.show(judged())
        val label = plannedShot.elements.single { it.resourceId == "label" }.ref

        val outcome = port.act(UiAction.Tap(Target.Ref(label)), plannedShot.id, judgedShot.id)

        assertTrue("no gesture", host.gestures.isEmpty())
        return outcome.status to made.filter { it.log.actions.isNotEmpty() }.map { it.viewIdResourceName to it.log.ids }
    }

    @Test
    fun aPressIsToldOnTheJudgedScreenByThatScreensOwnPairing() =
        runTest {
            // The press goes to the inner of two nested views alike but for long clicks. A read
            // between the plan and the judged screen finds the inner one not taking long clicks and
            // leaves it out as alike to the outer one; the judged screen keeps it again, with a new
            // ref, while the label below it keeps its own.
            fun screen(innerLong: Boolean): AccessibilityNodeInfo {
                val inner =
                    layout("inner") {
                        isClickable = true
                        isLongClickable = innerLong
                    }.with(label())
                return layout("outer") { isClickable = true }.with(inner)
            }

            val pressed =
                press({ screen(innerLong = true) }, { screen(innerLong = false) }, { screen(innerLong = true) })

            val click = listOf(AccessibilityNodeInfo.ACTION_CLICK)
            assertEquals(ActionOutcome.Status.Ok to listOf("$APP:id/inner" to click), pressed)
        }

    @Test
    fun aPressIsToldOnEachScreenByItsOwnRefsWhenAnAncestorRegainsADifferentOne() =
        runTest {
            // The row taking the press shrinks out of a read between the plan and the judged screen
            // while the label below it keeps its ref; restored, the row gets a new ref there. The
            // planned and the judged screen give the press to the same row under two refs.
            fun screen(shrunk: Boolean): AccessibilityNodeInfo {
                val row =
                    layout("row") {
                        isClickable = true
                        if (shrunk) setBoundsInScreen(Rect(0, 0, 1, 1))
                    }
                return row.with(label())
            }
            val rowRef = { shot: ScreenSnapshot -> shot.elements.single { it.resourceId == "row" }.ref }

            val pressed =
                press(
                    { screen(shrunk = false) },
                    { screen(shrunk = true) },
                    { screen(shrunk = false) },
                ) { planned, judged ->
                    assertTrue("the row has another ref on the judged screen", rowRef(planned) != rowRef(judged))
                }

            val click = listOf(AccessibilityNodeInfo.ACTION_CLICK)
            assertEquals(ActionOutcome.Status.Ok to listOf("$APP:id/row" to click), pressed)
        }
}
