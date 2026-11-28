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
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A tap at a point while a text elsewhere in the window changes, a clock ticking from 00:01 to
 * 00:02: the change gives every element of the window outside lists a new ref, so the element at
 * the point pairs with none of the screen the tap was planned on. It is still taken for the one
 * there then when nothing pairs with that one and the two say all the policy reads of them alike,
 * their pixels too, whether it takes the touch or is judged in the stead of one that does; it
 * differs when anything of it does. Without a tick, the pairing decides: an element it tells for
 * another one, or a planned one it gives to an element elsewhere, differs however alike.
 */
@RunWith(AndroidJUnit4::class)
class TickingTextTest {
    private val host = FakeHost()

    /** The point (500, 300), made at the pixel (500, 601). */
    private val point = Target.Point(500, 300)

    private val made = ActionOutcome.Status.Ok to 1
    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0

    private fun clock(time: String): AccessibilityNodeInfo =
        node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = time }

    /** A view taking touches without saying so, over the point, holding [inside]. */
    private fun box(
        bounds: Rect = Rect(0, 400, 1000, 1200),
        inside: List<AccessibilityNodeInfo> = emptyList(),
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ): AccessibilityNodeInfo =
        node("android.view.View", bounds) {
            viewIdResourceName = "$APP:id/box"
            setup()
        }.with(*inside.toTypedArray())

    /** A layout [id] at [bounds] holding [inside]. */
    private fun layout(
        id: String,
        bounds: Rect,
        vararg inside: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo =
        node("android.widget.FrameLayout", bounds) { viewIdResourceName = "$APP:id/$id" }.with(*inside)

    /** A field over the point showing [amount]. */
    private fun field(amount: String): AccessibilityNodeInfo =
        node("android.widget.EditText", Rect(300, 550, 700, 650)) {
            text = amount
            isEditable = true
            viewIdResourceName = "$APP:id/amount"
        }

    /**
     * Plans a tap at [point] on the clock at 00:01 and [planned], read at [detail], shows the clock
     * at [time] and [acted], and taps there: the status and how many gestures.
     */
    private suspend fun TestScope.tap(
        planned: () -> List<AccessibilityNodeInfo>,
        acted: () -> List<AccessibilityNodeInfo> = planned,
        time: String = "00:02",
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
    ): Pair<ActionOutcome.Status, Int> {
        host.gestures.clear()
        val port = mainPort(host)
        host.show(clock("00:01"), *planned().toTypedArray())
        val shot = port.snapshot(SnapshotOptions(detail = detail))
        host.show(clock(time), *acted().toTypedArray())

        return port.act(UiAction.Tap(point), shot.id, shot.id).status to host.gestures.size
    }

    @Test
    fun theTickGivesTheElementAtThePointANewRef() =
        runTest {
            // What the other cells stand on: the box is paired with nothing across the tick.
            val port = mainPort(host)
            val refs =
                listOf("00:01", "00:02").map { time ->
                    host.show(clock(time), box())
                    port
                        .snapshot()
                        .elements
                        .single { it.resourceId == "box" }
                        .ref
                }

            assertNotEquals(refs[0], refs[1])
        }

    @Test
    fun onePixelLowerTheBoxLiesWhereItDidIn0To999() =
        runTest {
            // What the pixels row below stands on; the bounds row moves it in 0–999 too.
            val port = mainPort(host)
            val bounds =
                listOf(Rect(0, 400, 1000, 1200), Rect(0, 401, 1000, 1200), Rect(0, 400, 1000, 1300)).map {
                    host.show(box(it))
                    port
                        .snapshot()
                        .elements
                        .single { element -> element.resourceId == "box" }
                        .bounds
                }

            assertEquals(listOf(true, false), listOf(bounds[1] == bounds[0], bounds[2] == bounds[0]))
        }

    @Test
    fun aViewTakingTouchesWithoutSayingSoIsTappedWhileTheClockTicks() =
        runTest {
            val seen = SnapshotDetail.entries.map { tap({ listOf(box()) }, detail = it) }

            assertEquals(List(2) { made }, seen)
        }

    @Test
    fun aFieldIsTappedWhileAClockFarAwayTicksAndNotOnceItShowsAnotherAmount() =
        runTest {
            val seen = listOf("5", "500").map { amount -> tap({ listOf(field("5")) }, { listOf(field(amount)) }) }

            assertEquals(listOf(made, moved), seen)
        }

    @Test
    fun aButtonIsTappedWhileTheClockTicks() =
        runTest {
            assertEquals(made, tap({ listOf(button("Pay", Rect(200, 550, 800, 650))) }))
        }

    @Test
    fun aButtonSayingSomethingElseIsNotTappedWhileTheClockTicks() =
        runTest {
            val pay = { listOf(button("Pay", Rect(200, 550, 800, 650))) }
            val cancel = { listOf(button("Cancel", Rect(200, 550, 800, 650))) }

            assertEquals(moved, tap(pay, cancel))
        }

    @Test
    fun aViewSayingSomethingElseInsideIsNotTappedWhileTheClockTicks() =
        runTest {
            // Off the point inside the box: a text, a slide of a carousel, a text in a row of a
            // list; the policy reads each as the box's. The box is shown in full detail only.
            val line = { said: String ->
                node("android.widget.TextView", Rect(300, 1100, 700, 1150)) { text = said }
            }
            val slide = { said: String ->
                node("android.widget.ImageView", Rect(300, 1100, 700, 1150)) { contentDescription = said }
            }
            val list = { said: String ->
                node("androidx.recyclerview.widget.RecyclerView", Rect(300, 1090, 700, 1160)) {
                    viewIdResourceName = "$APP:id/list"
                }.with(line(said))
            }
            val changes =
                listOf(
                    line to ("Cancel" to "Pay now"),
                    slide to ("Slide 1" to "Slide 2"),
                    list to ("Cancel" to "Pay now"),
                )
            val seen =
                changes.map { (inside, says) ->
                    val (before, after) = says
                    tap(
                        planned = { listOf(box(inside = listOf(inside(before)))) },
                        acted = { listOf(box(inside = listOf(inside(after)))) },
                        detail = SnapshotDetail.FULL,
                    )
                }

            assertEquals(List(3) { moved }, seen)
        }

    @Test
    fun aViewThatChangedAnythingElseIsNotTappedWhileTheClockTicks() =
        runTest {
            // Each alone: one pixel lower, the same in 0–999; taller, in 0–999 too; another kind of
            // view; a name; a hint; selected; a password; another view id.
            val atBox = Rect(0, 400, 1000, 1200)
            val changes: List<Pair<String, () -> AccessibilityNodeInfo>> =
                listOf(
                    "pixels" to { box(Rect(0, 401, 1000, 1200)) },
                    "bounds" to { box(Rect(0, 400, 1000, 1300)) },
                    "role" to {
                        node("android.widget.ImageView", atBox) { viewIdResourceName = "$APP:id/box" }
                    },
                    "name" to { box { contentDescription = "Map" } },
                    "hint" to { box { hintText = "Drag to pan" } },
                    "state" to { box { isSelected = true } },
                    "secret" to { box { isPassword = true } },
                    "view id" to { node("android.view.View", atBox) { viewIdResourceName = "$APP:id/pane" } },
                )
            val seen = changes.map { (what, changed) -> what to tap({ listOf(box()) }, { listOf(changed()) }) }

            assertEquals(changes.map { (what, _) -> what to moved }, seen)
        }

    @Test
    fun aViewThePairingTellsForAnotherIsNotTappedHoweverAlike() =
        runTest {
            // No tick. Two alike views in two layouts; the first layout goes, and the second comes
            // to its place with its view just where the first one was. The pairing tells the view
            // now at the point for the second one, not for the first, planned there: one kept, or
            // one the read left out, too small to keep. Views taking the touch without saying so,
            // and ones taking clicks.
            val seen =
                listOf(false, true).flatMap { clicks ->
                    val view = { bounds: Rect -> box(bounds) { isClickable = clicks } }
                    listOf(Rect(0, 1350, 1000, 1900), Rect(0, 1350, 1, 1351)).map { second ->
                        val planned = {
                            listOf(
                                layout("first", Rect(0, 350, 1000, 1250), view(Rect(0, 400, 1000, 1200))),
                                layout("second", Rect(0, 1300, 1000, 1950), view(second)),
                            )
                        }
                        val acted = {
                            listOf(layout("second", Rect(0, 350, 1000, 1250), view(Rect(0, 400, 1000, 1200))))
                        }
                        tap(planned, acted, time = "00:01")
                    }
                }

            assertEquals(List(4) { moved }, seen)
        }

    @Test
    fun aViewPlannedAtThePointThatLiesElsewhereNowIsNotTakenForOneAlikeThere() =
        runTest {
            // No tick. The planned view moves away with its layout; a new layout brings an alike
            // view, paired with nothing, where it was. A view taking the touch without saying so,
            // and one taking clicks.
            val seen =
                listOf(false, true).map { clicks ->
                    val view = { bounds: Rect -> box(bounds) { isClickable = clicks } }
                    val planned = { listOf(layout("first", Rect(0, 350, 1000, 1250), view(Rect(0, 400, 1000, 1200)))) }
                    val acted = {
                        listOf(
                            layout("first", Rect(0, 1300, 1000, 1950), view(Rect(0, 1350, 1000, 1900))),
                            layout("other", Rect(0, 350, 1000, 1250), view(Rect(0, 400, 1000, 1200))),
                        )
                    }
                    tap(planned, acted, time = "00:01")
                }

            assertEquals(List(2) { moved }, seen)
        }
}
