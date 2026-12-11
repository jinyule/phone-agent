package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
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
import org.robolectric.annotation.Config

/**
 * A tap at a point on an element whose identity is not reliable, on the screen it was planned on
 * and on the read the action begins with: a row the list's edge cut down to its controls, or an
 * element of a window the read could not finish (deeper than its depth budget, more nodes than
 * its node budget, a child it could not read). The pairing never pairs such an element, so the
 * check takes it for none of the screen's and the tap is not made, however alike the two are:
 * another record's control, or another card's, may have come to the same place (MOVED; a window
 * the node budget ran out in is refused before, COVERED). At either detail.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [UnreadableChildShadow::class])
class UnreliableReceiverTest {
    private val host = FakeHost()

    private val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0
    private val covered = ActionOutcome.Status.StaleRef(StaleReason.COVERED) to 0

    private fun text(
        said: String,
        bounds: Rect,
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ): AccessibilityNodeInfo =
        node("android.widget.TextView", bounds) {
            text = said
            setup()
        }

    /**
     * Shows [page] of [said], plans a tap at [point] on it read at each detail, shows the page of
     * [now] and taps: the status and the strokes made, for each detail.
     */
    private suspend fun TestScope.tap(
        point: Target.Point,
        said: String,
        now: String,
        page: (String) -> AccessibilityNodeInfo,
    ): List<Pair<ActionOutcome.Status, Int>> =
        SnapshotDetail.entries.map { detail ->
            host.gestures.clear()
            val port = mainPort(host)
            host.show(page(said))
            val shot = port.snapshot(SnapshotOptions(detail = detail))
            host.show(page(now))

            port.act(UiAction.Tap(point), shot.id, shot.id).status to host.gestures.size
        }

    /** Whether the element named [name] on [page] has a reliable identity, as the read gives it. */
    private fun reliable(
        name: String,
        page: AccessibilityNodeInfo,
    ): Boolean {
        host.show(page)
        val read = ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
        return read.elements
            .single { it.element.name == name }
            .identity.reliable
    }

    /**
     * A list that can scroll back, as Compose leaves it: the row at the top was cut by the list's
     * edge, only its Like left; the record below, whole, shows [record].
     */
    private fun residue(record: String): AccessibilityNodeInfo =
        node("android.view.View", Rect(0, 200, 1000, 1800)) {
            isScrollable = true
            collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }.with(
            node("android.view.View", Rect(0, 200, 1000, 260)).with(
                button("Like", Rect(700, 200, 1000, 260), viewId = "like"),
            ),
            node("android.view.View", Rect(0, 260, 1000, 860)).with(text(record, Rect(0, 270, 1000, 370))),
        )

    /**
     * A card whose Like comes first and whose title, [person], is what the read cannot get to: at
     * the end of a chain of layouts deeper than its depth budget ([Cut.DEPTH]), after more nodes
     * than its node budget ([Cut.NODES]), or a child it cannot read ([Cut.UNREADABLE]).
     */
    private fun card(
        person: String,
        cut: Cut,
    ): AccessibilityNodeInfo {
        val card =
            node("android.widget.LinearLayout", Rect(0, 300, 1000, 800))
                .with(button("Like", Rect(0, 500, 400, 600), viewId = "like"))
        val title = text(person, Rect(0, 400, 1000, 500)) { if (cut == Cut.UNREADABLE) viewIdResourceName = UNREADABLE }
        val holder =
            when (cut) {
                Cut.DEPTH -> (1..ScreenReader.MAX_DEPTH + 2).fold(card) { parent, _ -> hidden().also(parent::with) }
                Cut.NODES -> card.also { repeat(ScreenReader.MAX_NODES) { card.with(hidden()) } }
                Cut.UNREADABLE -> card
            }
        holder.with(title)
        return card
    }

    private fun hidden(): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", Rect(0, 400, 1000, 500)) { isVisibleToUser = false }

    private enum class Cut { DEPTH, NODES, UNREADABLE }

    @Test
    fun aRowCutDownToItsControlsIsNotTakenForTheOneThereWhenPlanned() =
        runTest {
            // The record below changes; its digits only, too. The Like at (850, 114), made at the
            // pixel (850, 229).
            val records = listOf("Bob" to "Cy", "订单 1001" to "订单 1002")
            val premise = records.flatMap { (said, now) -> listOf(said, now) }.map { reliable("Like", residue(it)) }
            val seen = records.map { (said, now) -> tap(Target.Point(850, 114), said, now, ::residue) }

            assertEquals(List(4) { false }, premise)
            assertEquals(List(2) { List(2) { moved } }, seen)
        }

    @Test
    fun aLikeOfACardTheReadCouldNotFinishIsNotTakenForTheOneThereWhenPlanned() =
        runTest {
            // Bob's card becomes Ada's; the read never gets to the title. The Like at (200, 275),
            // made at the pixel (200, 551).
            val premise = Cut.entries.map { reliable("Like", card("Bob", it)) }
            val seen = Cut.entries.map { cut -> tap(Target.Point(200, 275), "Bob", "Ada") { card(it, cut) } }

            assertEquals(List(3) { false }, premise)
            // The window the node budget ran out in is not taken for read at all ([NodeBudgetTouchTest]).
            assertEquals(listOf(moved, covered, moved).map { List(2) { _ -> it } }, seen)
        }
}
