package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rejudge
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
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
 * A send confirmed in a dialog with a heading of its own over a chat, on the real port and the
 * production rules (policy-rules.md §6.3, §6.5): the port pairs the dialog's 发送 by the dialog's
 * window alone, so the chat under it changing to another person does not make its ref stale. The
 * policy does: the card names the chat, the re-check after an approval asks again, and the send
 * made without one is refused before anything is touched.
 */
@RunWith(AndroidJUnit4::class)
class DialogOverChatTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    /** The send button of the dialog, as last shown. */
    private var send: AccessibilityNodeInfo? = null

    /** A chat with [to] and a draft (window 1) under a dialog headed 确认发送 with 发送 (window 2). */
    private fun FakeHost.chatUnderDialog(to: String) {
        val chat =
            node("android.widget.FrameLayout", GEOMETRY.pixels).with(
                node("android.widget.TextView", Rect(100, 80, 600, 200)) { text = to },
                node("android.widget.EditText", Rect(50, 1850, 800, 1950)) {
                    text = "同一份测试草稿"
                    isEditable = true
                    isFocused = true
                },
            )
        val button = button("发送", Rect(600, 1100, 860, 1220), viewId = "dialog_send")
        send = button
        val dialog =
            node("android.widget.FrameLayout", Rect(100, 800, 900, 1260)).with(
                node("android.widget.TextView", Rect(150, 840, 850, 920)) { text = "确认发送" },
                button,
            )
        windows = mapOf(0 to listOf(window(chat, id = 1, layer = 0), window(dialog, id = 2, layer = 1)))
    }

    private fun tapOf(planned: ScreenSnapshot): ToolCall {
        val ref = planned.elements.first { it.name == "发送" }.ref
        val args = mapOf("screen" to JsonPrimitive(planned.id.value), "ref" to JsonPrimitive(ref.value))
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_tap", JsonObject(args), "发消息")
    }

    private fun ctx(
        level: SecurityLevel,
        screen: ScreenSnapshot,
    ) = PolicyContext(task, level, unattended = false, screen = screen, operatedPackages = setOf(APP))

    private fun judged(
        call: ToolCall,
        c: PolicyContext,
    ): Verdict = rules.engine.evaluate(call, rules.resolver.resolve(call, RiskClass.WRITE, c.screen), c)

    private fun Verdict.shown(): String =
        when (this) {
            Verdict.Allow -> "Allow"
            is Verdict.Confirm -> "Confirm(target=${card.target})"
            is Verdict.HandOff -> "HandOff $kind"
            is Verdict.Refuse -> "Refuse $reason"
        }

    @Test
    fun `approved with the chat under the dialog changed to another person, the send is asked again`() =
        runTest(timeout = 60.seconds) {
            val host = FakeHost()
            val port = mainPort(host)
            host.chatUnderDialog("张三")
            val planned = port.snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF))
            val call = tapOf(planned)
            val asked = judged(call, ctx(SecurityLevel.CAUTIOUS, planned))
            assertEquals("Confirm(target=确认发送 · 张三)", asked.shown())
            host.chatUnderDialog("李四")
            val fresh = port.snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF))
            val approved =
                ctx(SecurityLevel.CAUTIOUS, fresh).copy(
                    approved = (asked as Verdict.Confirm).card,
                    approvedOn = JudgedRead(planned, rules.resolver.resolve(call, RiskClass.WRITE, planned)),
                )
            assertEquals("Confirm(target=确认发送 · 李四)", judged(call, approved).shown())
        }

    @Test
    fun `made without an approval with the chat under the dialog changed to another person, nothing is touched`() =
        runTest(timeout = 60.seconds) {
            val host = FakeHost()
            val port = mainPort(host)
            host.chatUnderDialog("张三")
            val planned = port.snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF))
            val call = tapOf(planned)
            val allowedIn = ctx(SecurityLevel.AUTONOMOUS, planned)
            assertEquals(Verdict.Allow, judged(call, allowedIn))
            host.chatUnderDialog("李四")
            val verdicts = mutableListOf<String>()
            val check =
                object : ActionCheck {
                    override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

                    override suspend fun proceed(
                        read: ScreenSnapshot,
                        match: TouchMatch,
                    ): Boolean {
                        val v =
                            rejudge(call, RiskClass.WRITE, read, match, allowedIn, rules.resolver, rules.engine).verdict
                        verdicts += "$match ${v.shown()}"
                        return v == Verdict.Allow
                    }
                }
            val ref = planned.elements.first { it.name == "发送" }.ref
            val outcome = port.act(UiAction.Tap(Target.Ref(ref)), planned.id, planned.id, check)
            assertEquals(
                "StaleRef(reason=REJUDGED) [EXACT Refuse call.changed_at_execution] 0 []",
                "${outcome.status} $verdicts ${host.gestures.size} ${checkNotNull(send).log.ids}",
            )
        }
}
