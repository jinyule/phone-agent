package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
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
 * the point pairs with none of the screen the tap was planned on, however alike the two are. The
 * check takes an element only by the pairing, never by what it says, as the policy reads the page
 * around the point too, and a change there (a checkout's title, a dialog's message) leaves the
 * element at the point saying all it said ([PageChangeTouchTest]). Paired again with the digits of
 * the window's labels left out, it is found: the port then asks its check with
 * [TouchMatch.DIGITS_ONLY], and taps only when the check agrees, which `ActionCheck.UNCHECKED` does
 * not (REJUDGED); the policy agrees only for a plain read or navigation ([RejudgeTouchTest]).
 * Without a tick, the pairing decides as well: an element it tells for another one, or a planned
 * one it gives to an element elsewhere, differs however alike (MOVED).
 */
@RunWith(AndroidJUnit4::class)
class TickingTextTest {
    private val host = FakeHost()

    /** The point (500, 300), made at the pixel (500, 601). */
    private val point = Target.Point(500, 300)

    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0
    private val rejudged = ActionOutcome.Status.StaleRef(StaleReason.REJUDGED) to 0
    private val made = ActionOutcome.Status.Ok to 1

    /** A check that agrees to every action, noting how its aim was found. */
    private class Agreeing : ActionCheck {
        val matches = ArrayList<TouchMatch>()

        override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

        override suspend fun proceed(
            read: ScreenSnapshot,
            match: TouchMatch,
        ): Boolean {
            matches += match
            return true
        }
    }

    private fun clock(time: String): AccessibilityNodeInfo =
        node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = time }

    /** A view taking touches without saying so, over the point. */
    private fun box(
        bounds: Rect = Rect(0, 400, 1000, 1200),
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ): AccessibilityNodeInfo =
        node("android.view.View", bounds) {
            viewIdResourceName = "$APP:id/box"
            setup()
        }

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
     * at [time] and [acted], and taps there asking [check]: the status and how many gestures.
     */
    private suspend fun TestScope.tap(
        planned: () -> List<AccessibilityNodeInfo>,
        acted: () -> List<AccessibilityNodeInfo> = planned,
        time: String = "00:02",
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
        check: ActionCheck = ActionCheck.UNCHECKED,
    ): Pair<ActionOutcome.Status, Int> {
        host.gestures.clear()
        val port = mainPort(host)
        host.show(clock("00:01"), *planned().toTypedArray())
        val shot = port.snapshot(SnapshotOptions(detail = detail))
        host.show(clock(time), *acted().toTypedArray())

        return port.act(UiAction.Tap(point), shot.id, shot.id, check).status to host.gestures.size
    }

    /** [tap] asking a check that agrees: the status, how many gestures, and how the aim was found. */
    private suspend fun TestScope.agreed(
        planned: () -> List<AccessibilityNodeInfo>,
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
        time: String = "00:02",
    ): Pair<Pair<ActionOutcome.Status, Int>, List<TouchMatch>> {
        val check = Agreeing()
        return tap(planned, time = time, detail = detail, check = check) to check.matches
    }

    private val shapes: Map<String, () -> List<AccessibilityNodeInfo>> =
        mapOf(
            // Judged in the stead of an element taking the touch.
            "a view taking touches without saying so" to { listOf(box()) },
            // The field shows the same amount.
            "a field" to { listOf(field("5")) },
            "a button" to { listOf(button("Pay", Rect(200, 550, 800, 650))) },
        )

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
    fun whatIsAtThePointIsFoundWithDigitsLeftOutAndTappedWhereTheCheckAgrees() =
        runTest {
            val seen = shapes.mapValues { (_, shape) -> SnapshotDetail.entries.map { agreed(shape, it) } }

            assertEquals(shapes.mapValues { List(2) { made to listOf(TouchMatch.DIGITS_ONLY) } }, seen)
        }

    @Test
    fun whatIsFoundOnlyWithDigitsLeftOutIsNotTappedWhereTheCheckTakesOnlyExactMatches() =
        runTest {
            val seen = shapes.mapValues { (_, shape) -> SnapshotDetail.entries.map { tap(shape, detail = it) } }

            assertEquals(shapes.mapValues { List(2) { rejudged } }, seen)
        }

    @Test
    fun withoutATickWhatIsAtThePointIsFoundExactly() =
        runTest {
            val seen = shapes.mapValues { (_, shape) -> agreed(shape, time = "00:01") }

            assertEquals(shapes.mapValues { made to listOf(TouchMatch.EXACT) }, seen)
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
