package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A send in a dialog the port read whole, over the app's window holding the draft field: when the
 * port did not read all of that window (the node budget ran out in it before the field, with or
 * without an unfocused field read before it), or could not read its root, no sure draft field is
 * found and the draft may be in what it did not read, so the send cannot be bound and asks at every
 * level, its card marked unverifiable (policy-rules.md §6.5). On the real port and the production
 * rules.
 */
@RunWith(AndroidJUnit4::class)
class UnreadWindowSendTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    /** The dialog asking to send, with 发送, in window 2 over window 1. */
    private fun dialog(): AccessibilityNodeInfo =
        node("android.widget.FrameLayout", Rect(100, 700, 900, 1300)).with(
            node("android.widget.TextView", Rect(150, 750, 850, 850)) { text = "确认发送？" },
            button("发送", Rect(500, 1100, 850, 1250), viewId = "send"),
        )

    /** The app's page: an unfocused search field at its top with [search], [filler] lines, then the draft field. */
    private fun page(
        filler: Int,
        search: Boolean = false,
    ): AccessibilityNodeInfo {
        val main = node("android.widget.FrameLayout", GEOMETRY.pixels)
        if (search) {
            main.with(
                node("android.widget.EditText", Rect(50, 20, 950, 90)) {
                    hintText = "搜索"
                    isEditable = true
                },
            )
        }
        repeat(filler) { main.with(node("android.widget.TextView", Rect(0, 0, 500, 100)) { text = "Item" }) }
        return main.with(
            node("android.widget.EditText", Rect(50, 1850, 800, 1950)) {
                text = "发给 测试甲 的草稿"
                isEditable = true
                isFocused = true
            },
        )
    }

    private fun tap(planned: ScreenSnapshot): ToolCall {
        val at =
            planned.elements
                .first { it.name == "发送" }
                .bounds
                .center()
        val args =
            mapOf("screen" to JsonPrimitive(planned.id.value), "x" to JsonPrimitive(at.x), "y" to JsonPrimitive(at.y))
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_tap", JsonObject(args), "发消息")
    }

    /** At each level, the tap on 发送 judged on [planned]: the card's unverifiable mark, or "allow". */
    private fun planned(planned: ScreenSnapshot): List<Any> {
        val call = tap(planned)
        return SecurityLevel.entries.map { level ->
            val ctx = PolicyContext(task, level, unattended = false, screen = planned, operatedPackages = setOf(APP))
            val intent = rules.resolver.resolve(call, RiskClass.WRITE, planned)
            when (val verdict = rules.engine.evaluate(call, intent, ctx)) {
                Verdict.Allow -> "allow"
                is Verdict.Confirm -> verdict.card.unverifiable
                else -> verdict.toString()
            }
        }
    }

    private val unbound = List(SecurityLevel.entries.size) { true }
    private val bound = listOf(false, false, "allow")

    @Test
    fun aSendInADialogOverAWindowTheNodeBudgetRanOutInBeforeTheDraftFieldIsAskedAtEveryLevel() =
        runTest(timeout = 90.seconds) {
            val host = FakeHost()
            val over = page(ScreenReader.MAX_NODES + 10)
            host.windows = mapOf(0 to listOf(window(dialog(), id = 2, layer = 2), window(over, id = 1, layer = 1)))
            val read = mainPort(host).snapshot()
            assertEquals(setOf(1), read.partialWindows)
            assertEquals(unbound, planned(read))
            host.windows = mapOf(0 to listOf(window(dialog(), id = 2, layer = 2), window(page(3), id = 1, layer = 1)))
            assertEquals(bound, planned(mainPort(host).snapshot()))
        }

    @Test
    fun aSendInADialogOverAWindowReadUpToAnUnfocusedSearchFieldOnlyIsAskedAtEveryLevel() =
        runTest(timeout = 90.seconds) {
            val host = FakeHost()
            val over = page(ScreenReader.MAX_NODES + 10, search = true)
            host.windows = mapOf(0 to listOf(window(dialog(), id = 2, layer = 2), window(over, id = 1, layer = 1)))
            val read = mainPort(host).snapshot()
            assertEquals(setOf(1), read.partialWindows)
            assertEquals(listOf("搜索"), read.elements.filter { it.role == ElementRole.INPUT }.map { it.hint })
            assertEquals(unbound, planned(read))
            val whole = page(3, search = true)
            host.windows = mapOf(0 to listOf(window(dialog(), id = 2, layer = 2), window(whole, id = 1, layer = 1)))
            assertEquals(bound, planned(mainPort(host).snapshot()))
        }

    @Test
    fun aSendInADialogOverAnAppWindowWhoseRootCannotBeReadIsAskedAtEveryLevel() =
        runTest(timeout = 90.seconds) {
            val host = FakeHost()
            host.windows = mapOf(0 to listOf(window(dialog(), id = 2, layer = 2), window(null, id = 1, layer = 1)))
            val read = mainPort(host).snapshot()
            assertEquals(setOf(1), read.partialWindows)
            assertEquals(unbound, planned(read))
        }

    @Test
    fun aSystemWindowWhoseRootCannotBeReadIsNotReadInPart() =
        runTest(timeout = 90.seconds) {
            val host = FakeHost()
            val system = window(null, id = 3, layer = 3, type = AccessibilityWindowInfo.TYPE_SYSTEM)
            host.windows =
                mapOf(0 to listOf(system, window(dialog(), id = 2, layer = 2), window(page(3), id = 1, layer = 1)))
            val read = mainPort(host).snapshot()
            assertEquals(emptySet<Int>(), read.partialWindows)
            assertEquals(bound, planned(read))
        }
}
