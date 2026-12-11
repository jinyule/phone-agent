package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rejudge
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

/**
 * ENTER and typing without a target act on the element the policy judged them by on the read they
 * were judged again on, or on nothing: the production rules and `rejudge` against the real port.
 * ENTER is judged by the first focused element the read shows, whatever it is; when that is not a
 * text field, the field holding input focus is not the one judged, and ENTER is stale (MOVED),
 * nothing done. Typing without a target is judged by the first focused text field. The shapes put a
 * focused element that is not a text field before the field and after it, and two focused fields
 * one way round, so that the port and the policy are compared whichever of them took the other
 * element.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [FocusShadow::class])
class FocusedElementJudgedTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    @After
    fun noFocus() {
        FocusShadow.focused = null
    }

    /** What the display shows, its focused text field holding input focus. */
    private enum class Shape {
        /** A focused message field. */
        MESSAGE_ALONE,

        /** A focused search field. */
        SEARCH_ALONE,

        /** A focused text saying search above a focused message field, in one window. */
        LABEL_FIRST,

        /** The same, the text in a window above the field's. */
        LABEL_ABOVE,

        /** A focused message field before a focused text saying search, in one window. */
        FIELD_FIRST,

        /** A focused search field before a focused message field, which holds input focus. */
        TWO_FIELDS,
    }

    /** The nodes of a fresh [Shape], by their resource id. */
    private class Nodes {
        val message = field("message", Rect(100, 1700, 900, 1800))
        val search = field("search", Rect(100, 600, 900, 700))
        val label =
            node("android.widget.TextView", Rect(100, 150, 900, 250)) {
                text = "搜索"
                isFocused = true
                viewIdResourceName = "$APP:id/label"
            }

        /** Ids of the nodes something was done on. */
        fun acted(): List<String> =
            listOf("label" to label, "search" to search, "message" to message)
                .filter {
                    it.second.log.ids
                        .isNotEmpty()
                }.map { it.first }

        private fun field(
            id: String,
            bounds: Rect,
        ): AccessibilityNodeInfo =
            node("android.widget.EditText", bounds) {
                text = "draft"
                isEditable = true
                isFocused = true
                viewIdResourceName = "$APP:id/$id"
                addAction(AccessibilityAction.ACTION_IME_ENTER)
            }
    }

    private fun FakeHost.shows(
        shape: Shape,
        nodes: Nodes,
    ) {
        val focused = if (shape == Shape.SEARCH_ALONE) nodes.search else nodes.message
        when (shape) {
            Shape.MESSAGE_ALONE, Shape.SEARCH_ALONE -> {
                show(focused)
            }

            Shape.LABEL_FIRST -> {
                show(nodes.label, focused)
            }

            Shape.LABEL_ABOVE -> {
                val above = node("android.widget.FrameLayout", Rect(0, 0, 1000, 400)).with(nodes.label)
                show(focused, extra = listOf(window(above, id = 2, layer = 5)))
            }

            Shape.FIELD_FIRST -> {
                show(focused, nodes.label)
            }

            Shape.TWO_FIELDS -> {
                show(nodes.search, focused)
            }
        }
        FocusShadow.focused = focused
    }

    private fun callOf(action: UiAction): ToolCall {
        val (name, args) =
            if (action is UiAction.Key) {
                "phone_key" to mapOf("key" to JsonPrimitive("enter"))
            } else {
                "phone_type" to mapOf("text" to JsonPrimitive("hello"))
            }
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), name, JsonObject(args), "继续")
    }

    /**
     * [action] planned on a fresh [shape] read at [detail] and judged again by the production rules
     * on the read it is made on: its status, the id of the element the policy took it to act on
     * there, and the ids of the nodes something was done on.
     */
    private suspend fun TestScope.made(
        action: UiAction,
        shape: Shape,
        detail: SnapshotDetail,
    ): String {
        val host = FakeHost()
        val nodes = Nodes()
        host.shows(shape, nodes)
        val port = mainPort(host)
        val planned = port.snapshot(SnapshotOptions(detail = detail))
        val call = callOf(action)
        val allowedIn =
            PolicyContext(
                task,
                SecurityLevel.STANDARD,
                unattended = false,
                screen = planned,
                operatedPackages = setOf(APP),
            )
        var judged: String? = "nothing, the check was not asked"
        val check =
            object : ActionCheck {
                override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

                override suspend fun proceed(
                    read: ScreenSnapshot,
                    match: TouchMatch,
                ): Boolean {
                    judged =
                        rules.resolver
                            .resolve(call, RiskClass.WRITE, read)
                            .target
                            ?.resourceId
                            ?.substringAfter("id/")
                    val again = rejudge(call, RiskClass.WRITE, read, match, allowedIn, rules.resolver, rules.engine)
                    return again.verdict == Verdict.Allow
                }
            }
        val outcome = port.act(action, planned.id, planned.id, check)
        return "${outcome.status} judged $judged acted ${nodes.acted()}"
    }

    @Test
    fun enterIsMadeOnlyOnAFocusedFieldThatIsTheFirstFocusedElementJudged() =
        runTest(timeout = 60.seconds) {
            val enter = UiAction.Key(SystemKey.ENTER)
            val cells = LinkedHashMap<String, String>()
            for (detail in SnapshotDetail.entries) {
                for (shape in Shape.entries) cells["$detail $shape"] = made(enter, shape, detail)
            }

            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED)
            val expected =
                mapOf(
                    Shape.MESSAGE_ALONE to
                        "${ActionOutcome.Status.StaleRef(StaleReason.REJUDGED)} judged message acted []",
                    Shape.SEARCH_ALONE to "${ActionOutcome.Status.Ok} judged search acted [search]",
                    Shape.LABEL_FIRST to "$moved judged label acted []",
                    Shape.LABEL_ABOVE to "$moved judged label acted []",
                    // The first focused element is the field holding input focus, judged as it is.
                    Shape.FIELD_FIRST to
                        "${ActionOutcome.Status.StaleRef(StaleReason.REJUDGED)} judged message acted []",
                    // Judged by the search field, which does not hold input focus.
                    Shape.TWO_FIELDS to "$moved judged search acted []",
                )
            assertEquals(
                cells.mapValues { (cell, _) ->
                    expected.getValue(Shape.valueOf(cell.substringAfter(' ')))
                },
                cells,
            )
        }

    @Test
    fun enterAndTypingWithoutATargetActOnlyOnTheElementThePolicyJudgedThemBy() =
        runTest(timeout = 60.seconds) {
            val cells = LinkedHashMap<String, String>()
            for (detail in SnapshotDetail.entries) {
                for (shape in Shape.entries) {
                    for (action in listOf(UiAction.Key(SystemKey.ENTER), UiAction.Type(null, "hello"))) {
                        cells["$detail $shape $action"] = made(action, shape, detail)
                    }
                }
            }

            // Acted on nothing, or on exactly the element judged.
            val elsewhere =
                cells.filterValues { cell ->
                    val judged = cell.substringAfter(" judged ").substringBefore(" acted ")
                    val acted = cell.substringAfter(" acted ")
                    acted != "[]" && acted != "[$judged]"
                }
            assertEquals(emptyMap<String, String>(), elsewhere)
            // Typing goes to the focused field past a focused text before or after it, as the policy
            // judged; not to a field after the one judged.
            val typing = UiAction.Type(null, "hello")
            val typed =
                cells.filterKeys { cell ->
                    cell.endsWith(" $typing") &&
                        listOf(Shape.LABEL_FIRST, Shape.FIELD_FIRST, Shape.TWO_FIELDS).any { cell.contains(" $it ") }
                }
            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED)
            assertEquals(
                typed.mapValues { (cell, _) ->
                    if (cell.contains(
                            " ${Shape.TWO_FIELDS} ",
                        )
                    ) {
                        "$moved judged search acted []"
                    } else {
                        "message acted [message]"
                    }
                },
                typed.mapValues { (cell, made) ->
                    if (cell.contains(" ${Shape.TWO_FIELDS} ")) made else made.substringAfter(" judged ")
                },
            )
        }
}
