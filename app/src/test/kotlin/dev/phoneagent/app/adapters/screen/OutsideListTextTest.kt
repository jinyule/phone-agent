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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Texts outside lists in a send's window that change on their own (a status under the title, a
 * count on the back button, a clock) do not bind the send (policy-rules.md §6.5): on the real port
 * and the production rules, what a send by ref or at a point comes to, made without an approval
 * (A) and re-checked after one (C), is what the pairing alone makes of it, as before the binding.
 * A send by ref is stale as its window changed or asked again with its ref gone; at a point it is
 * stale (MOVED), refused as a change of digits, or re-checked through; a new message in the
 * conversation's list changes nothing.
 */
@RunWith(AndroidJUnit4::class)
class OutsideListTextTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    /** A chat with 张三: the back button, the status, a clock, the conversation, the draft and 发送. */
    private class Page(
        val status: String = "在线",
        val back: String = "返回(3)",
        val clock: String = "10:00",
        val messages: List<String> = listOf("你好"),
    )

    private fun text(
        said: String,
        bounds: Rect,
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    private fun FakeHost.page(p: Page) {
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 300, 1000, 1700)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            }.with(
                *p.messages
                    .mapIndexed { i, m ->
                        node("android.widget.FrameLayout", Rect(0, 320 + i * 120, 1000, 420 + i * 120))
                            .with(text(m, Rect(100, 330 + i * 120, 900, 410 + i * 120)))
                    }.toTypedArray(),
            )
        show(
            button(p.back, Rect(0, 40, 90, 140), viewId = "back"),
            text("张三", Rect(100, 40, 600, 100)),
            text(p.status, Rect(100, 110, 600, 160)),
            text(p.clock, Rect(700, 110, 900, 160)),
            list,
            node("android.widget.EditText", Rect(50, 1850, 800, 1950)) {
                text = "同一份测试草稿"
                isEditable = true
                isFocused = true
            },
            button("发送", Rect(850, 1850, 990, 1950), viewId = "send"),
        )
    }

    private fun sendOf(s: ScreenSnapshot) = s.elements.first { it.name == "发送" }

    private fun call(
        planned: ScreenSnapshot,
        byRef: Boolean,
    ): ToolCall {
        val send = sendOf(planned)
        val at =
            if (byRef) {
                mapOf("ref" to JsonPrimitive(send.ref.value))
            } else {
                val c = send.bounds.center()
                mapOf("x" to JsonPrimitive(c.x), "y" to JsonPrimitive(c.y))
            }
        val args = mapOf("screen" to JsonPrimitive(planned.id.value)) + at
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

    /** C: asked on P in 谨慎, approved, re-checked on S' with the page [changed]. */
    private suspend fun TestScope.recheck(
        changed: Page,
        byRef: Boolean,
    ): String {
        val host = FakeHost()
        val port = mainPort(host)
        host.page(Page())
        val p = port.snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF))
        val c = call(p, byRef)
        val card = (judged(c, ctx(SecurityLevel.CAUTIOUS, p)) as Verdict.Confirm).card
        host.page(changed)
        val s = port.snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF))
        val asked = JudgedRead(p, rules.resolver.resolve(c, RiskClass.WRITE, p))
        return judged(c, ctx(SecurityLevel.CAUTIOUS, s).copy(approved = card, approvedOn = asked)).shown()
    }

    /** A: allowed on the page in 自主, made with the page [changed]: the outcome, strokes and verdicts at execution. */
    private suspend fun TestScope.made(
        changed: Page,
        byRef: Boolean,
    ): String {
        val host = FakeHost()
        val port = mainPort(host)
        host.page(Page())
        val p = port.snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF))
        val c = call(p, byRef)
        val allowedIn = ctx(SecurityLevel.AUTONOMOUS, p)
        assertEquals(Verdict.Allow, judged(c, allowedIn))
        host.page(changed)
        val verdicts = mutableListOf<String>()
        val check =
            object : ActionCheck {
                override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

                override suspend fun proceed(
                    read: ScreenSnapshot,
                    match: TouchMatch,
                ): Boolean {
                    val v = rejudge(c, RiskClass.WRITE, read, match, allowedIn, rules.resolver, rules.engine).verdict
                    verdicts += "$match ${v.shown()}"
                    return v == Verdict.Allow
                }
            }
        val target = if (byRef) Target.Ref(sendOf(p).ref) else sendOf(p).bounds.center()
        val outcome = port.act(UiAction.Tap(target), p.id, p.id, check)
        return "${outcome.status} ${host.gestures.size} ${verdicts.ifEmpty { listOf("unasked") }}"
    }

    /** C by ref, A by ref, C at a point, A at a point, for the page changed to [changed]. */
    private suspend fun TestScope.cells(changed: Page): List<String> =
        listOf(recheck(changed, true), made(changed, true), recheck(changed, false), made(changed, false))

    private val windowChanged = "StaleRef(reason=WINDOW_CHANGED) 0 [unasked]"

    // Asked again with the ref gone: the card names the recipient, the send button paired on S'.
    private val askedWithoutRef = "Confirm(target=张三)"
    private val digits = "StaleRef(reason=REJUDGED) 0 [DIGITS_ONLY Refuse call.changed_digits]"

    @Test
    fun aStatusUnderTheTitleThatChangesComesToWhatThePairingMakesOfIt() =
        runTest(timeout = 60.seconds) {
            val expected = listOf(askedWithoutRef, windowChanged, "Allow", "StaleRef(reason=MOVED) 0 [unasked]")
            assertEquals(expected, cells(Page(status = "正在输入…")))
        }

    @Test
    fun aCountOnTheBackButtonOrAClockThatChangesComesToWhatThePairingMakesOfIt() =
        runTest(timeout = 60.seconds) {
            val expected = listOf(askedWithoutRef, windowChanged, "Allow", digits)
            assertEquals(expected, cells(Page(back = "返回(4)")))
            assertEquals(expected, cells(Page(clock = "10:01")))
        }

    @Test
    fun aNewMessageInTheConversationOrNoChangeLetsTheSendThrough() =
        runTest(timeout = 60.seconds) {
            val expected = listOf("Allow", "Ok 0 [EXACT Allow]", "Allow", "Ok 1 [EXACT Allow]")
            assertEquals(expected, cells(Page(messages = listOf("你好", "在吗"))))
            assertEquals(expected, cells(Page()))
        }
}
