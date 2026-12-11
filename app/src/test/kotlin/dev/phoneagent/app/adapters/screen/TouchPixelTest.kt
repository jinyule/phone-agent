package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A touch is checked at the very pixel it is made at: the one whole pixel the policy's 0–999
 * point gives ([DisplayGeometry.toPixel]), for a tap at a point and for a press by ref at an
 * element's center alike, made there by a gesture and by the helper. The display is 1000 × 2000
 * pixels: a column of pixels per 0–999 cell across, two rows per cell down.
 */
@RunWith(AndroidJUnit4::class)
class TouchPixelTest {
    private val host = FakeHost()

    private val welcome = node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" }

    /** Strokes as made: each one's points. */
    private fun strokes(): List<List<PixelPoint>> =
        host.gestures.flatMap { (_, strokes) ->
            strokes.map(Stroke::points)
        }

    @Test
    fun aPressAtTheCenterIsMadeAtThePixelItWasCheckedAt() =
        runTest {
            // The label spans pixels 490–509 across, 0–999 cells 490–509: its center cell is 499,
            // the pixel 499, while the middle of its pixels lies on 500. A control coming up from
            // pixel 500 on is not at the center the policy judged, nor where the touch is made; one
            // from pixel 499 on is at both. The control has no name, so the label keeps its ref.
            val label = { node("android.widget.TextView", Rect(490, 480, 510, 520)) { text = "Preview" } }
            val control = { left: Int ->
                node("android.widget.ImageView", Rect(left, 480, 510, 520)) {
                    viewIdResourceName = "$APP:id/next"
                    isClickable = true
                }
            }
            val seen =
                listOf(500, 499).associateWith { left ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.show(welcome)
                    port.snapshot()
                    host.show(label())
                    val planned = port.snapshot()
                    host.show(label(), control(left))
                    val ref = planned.elements.single { it.name == "Preview" }.ref

                    port.act(UiAction.Tap(Target.Ref(ref)), planned.id, planned.id).status to strokes()
                }

            assertEquals(
                mapOf(
                    500 to (ActionOutcome.Status.Ok to listOf(listOf(PixelPoint(499f, 499f)))),
                    499 to (ActionOutcome.Status.StaleRef(StaleReason.MOVED) to emptyList()),
                ),
                seen,
            )
        }

    @Test
    fun aPixelOutsideWhatThePolicyFoundInItsCellIsNotTouched() =
        runTest {
            // The point (500, 249) is the cell of pixel rows 498 and 499; the touch is made on row
            // 499. A button ending below row 498 holds the cell, as the policy reads it, but not the
            // pixel: the touch would miss what the policy judged it reaches. One ending below row
            // 499 holds both.
            val seen =
                listOf(499, 500).associateWith { bottom ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.show(button("Pay", Rect(0, 400, 1000, bottom)))
                    val planned = port.snapshot()

                    port.act(UiAction.Tap(Target.Point(500, 249)), planned.id, planned.id).status to strokes()
                }

            assertEquals(
                mapOf(
                    499 to (ActionOutcome.Status.StaleRef(StaleReason.MOVED) to emptyList()),
                    500 to (ActionOutcome.Status.Ok to listOf(listOf(PixelPoint(500f, 499f)))),
                ),
                seen,
            )
        }

    @Test
    fun theHelperTouchesThePixelThatWasChecked() =
        runTest {
            // The gesture is refused, so the helper makes the touch. The point (500, 250) is made at
            // pixel (500, 501); a button come up from pixel 501 across is not there.
            val injected = ArrayList<Stroke>()
            val injector =
                object : InputInjector {
                    override suspend fun stroke(
                        displayId: Int,
                        stroke: Stroke,
                    ): Boolean = injected.add(stroke)

                    override suspend fun key(
                        displayId: Int,
                        key: SystemKey,
                    ): Boolean = false
                }
            host.gestureAnswer = GestureAnswer.REFUSED
            val port = mainPort(host, injector = injector)
            host.show(welcome)
            val planned = port.snapshot()
            host.show(welcome, button("Buy", Rect(501, 480, 600, 560)))

            val outcome = port.act(UiAction.Tap(Target.Point(500, 250)), planned.id, planned.id)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            val (xs, ys, _) = HelperInput.pointsOf(injected.single())
            assertEquals(listOf(500, 500) to listOf(501, 501), xs.toList() to ys.toList())
        }

    @Test
    fun theLastCellOfANarrowDisplayIsCheckedOnTheLastPixel() =
        runTest {
            // On a display 720 pixels across, the cell 999 holds no pixel: a touch there is made on
            // the last pixel, 719, whose cell is 998. A button on that pixel is in cell 998 as the
            // policy reads it, not in 999: at 999 the touch would reach what the policy did not find
            // there, at 998 what it did.
            host.sizes = mapOf(0 to Size(720, 1600))
            val seen =
                listOf(999, 998).associateWith { x ->
                    host.gestures.clear()
                    val port = mainPort(host)
                    host.show(button("Done", Rect(700, 1500, 720, 1600)))
                    val planned = port.snapshot()

                    port.act(UiAction.Tap(Target.Point(x, 999)), planned.id, planned.id).status to strokes()
                }

            assertEquals(
                mapOf(
                    999 to (ActionOutcome.Status.StaleRef(StaleReason.MOVED) to emptyList()),
                    998 to (ActionOutcome.Status.Ok to listOf(listOf(PixelPoint(719f, 1599f)))),
                ),
                seen,
            )
        }
}
