package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

/**
 * ENTER and typing without a target go to the field holding input focus only when it is the field
 * the policy judged them by on the read they were judged again on: focus that moved to another
 * field of the same app while the check ran makes them stale (MOVED), nothing done.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [FocusShadow::class])
class FocusedFieldTest {
    private val host = FakeHost()

    @After
    fun noFocus() {
        FocusShadow.focused = null
    }

    /** A search field with focus and a message field below it, nothing done on either. */
    private class Fields {
        val search = field("search", Rect(100, 200, 900, 300))
        val message = field("message", Rect(100, 1700, 900, 1800))

        init {
            search.isFocused = true
            FocusShadow.focused = search
        }

        /** Moves input focus to [message], as the app does when it is given focus. */
        fun focusMessage() {
            search.isFocused = false
            message.isFocused = true
            FocusShadow.focused = message
        }

        private fun field(
            id: String,
            bounds: Rect,
        ): AccessibilityNodeInfo =
            node("android.widget.EditText", bounds) {
                text = "draft"
                isEditable = true
                viewIdResourceName = "$APP:id/$id"
                addAction(AccessibilityAction.ACTION_IME_ENTER)
            }
    }

    /** When input focus goes to the message field, if at all. */
    private enum class Moves { NEVER, WHILE_CHECKED, BEFORE_THE_PORT_LOOKS }

    /**
     * What [action] ends with on a fresh [Fields] read at [detail], focus moved to the message field
     * as [moves] says: its status, and the actions on the search and the message field. Before the
     * port looks, the message field holds input focus while the nodes the read walked still say the
     * search field has it: focus moved between the read and the port's look for the focused field.
     */
    private suspend fun TestScope.made(
        action: UiAction,
        detail: SnapshotDetail,
        moves: Moves,
    ): String {
        val fields = Fields()
        host.show(fields.search, fields.message)
        val port = mainPort(host)
        val planned = port.snapshot(SnapshotOptions(detail = detail))
        if (moves == Moves.BEFORE_THE_PORT_LOOKS) FocusShadow.focused = fields.message
        val check =
            ActionCheck {
                if (moves == Moves.WHILE_CHECKED) fields.focusMessage()
                true
            }
        val outcome = port.act(action, planned.id, planned.id, check)
        return "${outcome.status} search ${fields.search.log.ids} message ${fields.message.log.ids}"
    }

    @Test
    fun enterAndTypingWithoutATargetAreNotMadeOnAFieldOtherThanTheOneJudged() =
        runTest(timeout = 60.seconds) {
            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED)
            val cells = LinkedHashMap<String, String>()
            for (detail in SnapshotDetail.entries) {
                for (moves in listOf(Moves.WHILE_CHECKED, Moves.BEFORE_THE_PORT_LOOKS)) {
                    for (action in listOf(UiAction.Key(SystemKey.ENTER), UiAction.Type(null, "hello"))) {
                        cells["$detail $moves $action"] = made(action, detail, moves)
                    }
                }
            }

            assertEquals(cells.mapValues { "$moved search [] message []" }, cells)
            assertEquals("no gesture, no key", 0, host.gestures.size + host.globalActions.size)
        }

    @Test
    fun enterWhoseJudgedFieldLostFocusIsStaleAndOneWithoutAFieldFails() =
        runTest(timeout = 60.seconds) {
            val cells = LinkedHashMap<String, String>()
            for (detail in SnapshotDetail.entries) {
                // The field judged loses focus while the check runs.
                val lost = Fields()
                host.show(lost.search, lost.message)
                val port = mainPort(host)
                val planned = port.snapshot(SnapshotOptions(detail = detail))
                val check =
                    ActionCheck {
                        lost.search.isFocused = false
                        FocusShadow.focused = null
                        true
                    }
                cells["$detail lost"] =
                    "${port.act(UiAction.Key(SystemKey.ENTER), planned.id, planned.id, check).status}"
                // No field had focus on the read either.
                val none = Fields()
                none.search.isFocused = false
                FocusShadow.focused = null
                host.show(none.search, none.message)
                val read = port.snapshot(SnapshotOptions(detail = detail))
                cells["$detail none"] = "${port.act(UiAction.Key(SystemKey.ENTER), read.id, read.id) { true }.status}"
                assertEquals("$detail", "[] []", "${lost.search.log.ids} ${none.search.log.ids}")
            }

            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED)
            val failed = ActionOutcome.Status.Failed("no focused text field to press enter in")
            assertEquals(cells.mapValues { (cell, _) -> if (cell.endsWith("lost")) "$moved" else "$failed" }, cells)
            assertEquals("no gesture, no key", 0, host.gestures.size + host.globalActions.size)
        }

    @Test
    fun enterAndTypingWithoutATargetGoToTheFieldJudgedWhenFocusStays() =
        runTest(timeout = 60.seconds) {
            for (detail in SnapshotDetail.entries) {
                val enter = made(UiAction.Key(SystemKey.ENTER), detail, Moves.NEVER)
                val typed = made(UiAction.Type(null, "hello"), detail, Moves.NEVER)

                val imeEnter = AccessibilityAction.ACTION_IME_ENTER.id
                assertEquals("$detail", "${ActionOutcome.Status.Ok} search [$imeEnter] message []", enter)
                // The fixture's field keeps its text, so typing fails; it went to the search field.
                assertFalse("$detail: $typed", typed.startsWith("StaleRef"))
                assertNotEquals("$detail", "[]", typed.substringAfter("search ").substringBefore(" message"))
                assertEquals("$detail", "message []", typed.substringAfter("] "))
            }
        }
}
