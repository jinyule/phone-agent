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
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A clickable container without a label of its own whose name the read's node budget ran out in
 * (its first child's text queried, the second's not) has no name: what was found of it is no
 * label the rules may take for the whole one ("搜索" for a search button, "取消" for a way out,
 * "清空缓存" for a harmless delete, "发送验证码" for a code sent to the user, "清空" for clearing a
 * field, "确认" for a generic button). It is judged as a control that shows no text, by its
 * resource id where it has one. On the real port and the production rules, at every level.
 */
@RunWith(AndroidJUnit4::class)
class CutNamePolicyTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    // One node for every filler: the fixtures keep each node they make for the rest of the test JVM.
    private val filler = node("android.widget.TextView", Rect(0, 0, 500, 100)) { text = "Item" }

    /** On the bottom row, right of the message field. */
    private val rowBox = Rect(800, 1850, 980, 1950)

    private fun text(
        said: String,
        bounds: Rect,
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    /** A focused message field (not a search field) holding a draft, on the bottom row at [bounds]. */
    private fun field(bounds: Rect): AccessibilityNodeInfo =
        node("android.widget.EditText", bounds) {
            hintText = "发消息"
            text = "给张三转账1000元"
            isEditable = true
            isFocused = true
            addAction(AccessibilityAction.ACTION_IME_ENTER)
        }

    /**
     * The display read, showing the leaves [before], fillers, then a clickable container with view
     * id [id] at [box] holding the texts [said] side by side: with ten fillers, all within the node
     * budget; with as many as leave the container's name one query, its name cut after the first.
     */
    private suspend fun TestScope.read(
        before: List<AccessibilityNodeInfo>,
        box: Rect,
        id: String,
        said: List<String>,
        cut: Boolean,
    ): ScreenSnapshot {
        // The root, the leaves before, the fillers and the container are a query each.
        val fillers = if (cut) ScreenReader.MAX_NODES - 3 - before.size else 10
        val left = Rect(box.left, box.top, box.centerX(), box.bottom)
        val right = Rect(box.centerX(), box.top, box.right, box.bottom)
        val container =
            node("android.widget.LinearLayout", box) {
                isClickable = true
                viewIdResourceName = "$APP:id/$id"
            }.with(text(said[0], left), text(said[1], right))
        val host = FakeHost()
        host.show(*before.toTypedArray(), *Array(fillers) { filler }, container)
        return mainPort(host).snapshot()
    }

    /** How the production rules judge [tool] with [args] on [screen] at each level: the intent's kind, the verdict. */
    private fun judged(
        screen: ScreenSnapshot,
        tool: String,
        args: Map<String, JsonPrimitive>,
        unattended: Boolean = false,
    ): List<String> {
        val call = ToolCall(ToolCallId("c1"), task, SessionId("s1"), tool, JsonObject(args), "继续")
        return SecurityLevel.entries.map { level ->
            val ctx = PolicyContext(task, level, unattended, screen = screen, operatedPackages = setOf(APP))
            val intent = rules.resolver.resolve(call, RiskClass.WRITE, screen)
            val verdict =
                when (val v = rules.engine.evaluate(call, intent, ctx)) {
                    Verdict.Allow -> "allow"
                    is Verdict.Confirm -> "confirm ${v.card.reason}"
                    is Verdict.HandOff -> "hand off ${v.kind}"
                    is Verdict.Refuse -> "refuse ${v.reason}"
                }
            "${intent.kind} $verdict"
        }
    }

    /** The element with view id [id]. */
    private fun ScreenSnapshot.withId(id: String): UiElement = elements.single { it.resourceId == id }

    private fun ScreenSnapshot.named(id: String): String? = withId(id).name

    /** The tap by ref on the container with view id [id], judged on [screen]. */
    private fun tap(
        screen: ScreenSnapshot,
        id: String,
        unattended: Boolean = false,
    ): List<String> {
        val ref = screen.withId(id).ref.value
        val args = mapOf("screen" to JsonPrimitive(screen.id.value), "ref" to JsonPrimitive(ref))
        return judged(screen, "phone_tap", args, unattended)
    }

    @Test
    fun enterInAMessageFieldBesideAContainerCutAfterSearchIsOutward() =
        runTest(timeout = 90.seconds) {
            val enter = mapOf("key" to JsonPrimitive("enter"))
            val said = listOf("搜索", "并发送")
            val whole = read(listOf(field(Rect(50, 1850, 780, 1950))), rowBox, "box", said, cut = false)
            assertEquals("搜索 并发送", whole.named("box"))
            assertEquals(
                listOf("OUTWARD confirm OUTWARD", "OUTWARD confirm OUTWARD", "OUTWARD allow"),
                judged(whole, "phone_key", enter),
            )
            val cut = read(listOf(field(Rect(50, 1850, 780, 1950))), rowBox, "box", said, cut = true)
            assertEquals(setOf(1), cut.partialWindows)
            // The field is no search field: the send of a window read in part is asked at every level.
            assertEquals(List(3) { "OUTWARD confirm OUTWARD" }, judged(cut, "phone_key", enter))
            assertEquals(null, cut.named("box"))
        }

    @Test
    fun aContainerCutAfterCancelOnALoginPageIsHandedOff() =
        runTest(timeout = 90.seconds) {
            val login = listOf(text("验证码登录", Rect(50, 200, 900, 300)))
            val cut = read(login, rowBox, "box", listOf("取消", "订单"), cut = true)
            assertEquals(List(3) { "NAVIGATE hand off LOGIN" }, tap(cut, "box"))
            assertEquals(null, cut.named("box"))
        }

    @Test
    fun aContainerCutAfterClearCacheIsJudgedByItsIdAsADelete() =
        runTest(timeout = 90.seconds) {
            val cut = read(emptyList(), rowBox, "delete", listOf("清空缓存", "删除账号"), cut = true)
            assertEquals(
                listOf("DELETE confirm DELETE", "DELETE confirm DELETE", "DELETE allow"),
                tap(cut, "delete"),
            )
            assertEquals(null, cut.named("delete"))
        }

    @Test
    fun aContainerCutAfterSendCodeIsJudgedByItsIdAsASend() =
        runTest(timeout = 90.seconds) {
            val cut = read(emptyList(), rowBox, "send", listOf("发送验证码", "给张三"), cut = true)
            assertEquals(List(3) { "OUTWARD confirm OUTWARD" }, tap(cut, "send"))
            assertEquals(null, cut.named("send"))
        }

    @Test
    fun aContainerCutAfterClearInAFieldIsJudgedByItsIdAsADelete() =
        runTest(timeout = 90.seconds) {
            val inField = listOf(field(Rect(50, 1850, 980, 1950)))
            val cut = read(inField, Rect(800, 1860, 970, 1940), "delete", listOf("清空", "所有记录"), cut = true)
            assertEquals(
                listOf("DELETE confirm DELETE", "DELETE confirm DELETE", "DELETE allow"),
                tap(cut, "delete"),
            )
            assertEquals(null, cut.named("delete"))
        }

    @Test
    fun aContainerCutAfterConfirmIsJudgedByItsIdAsAPaymentRefusedUnattended() =
        runTest(timeout = 90.seconds) {
            val cut = read(emptyList(), rowBox, "pay", listOf("确认", "支付 ¥100"), cut = true)
            assertEquals(List(3) { "SPEND refuse spend.unattended" }, tap(cut, "pay", unattended = true))
            assertEquals(null, cut.named("pay"))
        }
}
