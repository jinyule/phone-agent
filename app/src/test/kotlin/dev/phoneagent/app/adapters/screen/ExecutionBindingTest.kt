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
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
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
 * A send allowed on one page and made once what it sends, or to whom, changed where its card shows
 * no change: on the real port and the production rules, judged again on the port's read
 * ([rejudge]), it is not made (REJUDGED, no stroke), with or without an approval, at both details;
 * on the page unchanged it is made. The draft past the port's cut differs by the digest the port
 * gives of it; a number the card masks alike, and a recipient in another row of the list the send
 * is in, by the binding's own comparison.
 */
@RunWith(AndroidJUnit4::class)
class ExecutionBindingTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    /** The point (500, 300), made at the pixel (500, 601), on the send button. */
    private val point = Target.Point(500, 300)
    private val send = Rect(480, 550, 530, 650)

    private val rejudged = ActionOutcome.Status.StaleRef(StaleReason.REJUDGED) to 0
    private val made = ActionOutcome.Status.Ok to 1

    private fun text(
        said: String,
        bounds: Rect = Rect(100, 100, 900, 170),
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    private fun draft(said: String): AccessibilityNodeInfo =
        node("android.widget.EditText", Rect(100, 900, 900, 1000)) {
            text = said
            isEditable = true
            isFocused = true
        }

    private fun tap(planned: ScreenSnapshot): ToolCall {
        val args =
            mapOf(
                "screen" to JsonPrimitive(planned.id.value),
                "x" to JsonPrimitive(point.x),
                "y" to JsonPrimitive(point.y),
            )
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_tap", JsonObject(args), "发消息")
    }

    private fun context(
        level: SecurityLevel,
        screen: ScreenSnapshot,
    ) = PolicyContext(task, level, unattended = false, screen = screen, operatedPackages = setOf(APP))

    private fun judged(
        call: ToolCall,
        ctx: PolicyContext,
    ): Verdict = rules.engine.evaluate(call, rules.resolver.resolve(call, RiskClass.WRITE, ctx.screen), ctx)

    /**
     * Shows [page] (its first form), plans the tap on it at [detail], has it allowed (in 自主) or
     * approved (in 标准, then allowed on a fresh read, the re-check's S'), shows [page] [changed]
     * or not, and taps: the status and the strokes made.
     */
    private suspend fun TestScope.seen(
        page: FakeHost.(changed: Boolean) -> Unit,
        approve: Boolean,
        detail: SnapshotDetail,
        changed: Boolean,
    ): Pair<ActionOutcome.Status, Int> {
        val host = FakeHost()
        val port = mainPort(host)
        host.page(false)
        val planned = port.snapshot(SnapshotOptions(detail = detail))
        val call = tap(planned)
        val level = if (approve) SecurityLevel.STANDARD else SecurityLevel.AUTONOMOUS
        val allowedIn =
            if (approve) {
                val card = (judged(call, context(level, planned)) as Verdict.Confirm).card
                val asked = JudgedRead(planned, rules.resolver.resolve(call, RiskClass.WRITE, planned))
                context(
                    level,
                    port.snapshot(SnapshotOptions(detail = detail)),
                ).copy(approved = card, approvedOn = asked)
            } else {
                context(level, planned)
            }
        assertEquals("allowed first", Verdict.Allow, judged(call, allowedIn))
        host.page(changed)
        val check =
            object : ActionCheck {
                override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

                override suspend fun proceed(
                    read: ScreenSnapshot,
                    match: TouchMatch,
                ): Boolean =
                    rejudge(call, RiskClass.WRITE, read, match, allowedIn, rules.resolver, rules.engine).verdict ==
                        Verdict.Allow
            }
        val outcome = port.act(UiAction.Tap(point), planned.id, allowedIn.screen!!.id, check)
        return outcome.status to host.gestures.size
    }

    /** [page] changed and, as the control, unchanged: without and with an approval, at each detail. */
    private suspend fun TestScope.cells(
        page: FakeHost.(changed: Boolean) -> Unit,
    ): List<Pair<ActionOutcome.Status, Int>> =
        listOf(false, true).flatMap { approve ->
            SnapshotDetail.entries.flatMap { detail ->
                listOf(seen(page, approve, detail, changed = true), seen(page, approve, detail, changed = false))
            }
        }

    private val expected = List(4) { listOf(rejudged, made) }.flatten()

    @Test
    fun aDraftChangedPastThePortsCutIsNotSent() =
        runTest(timeout = 90.seconds) {
            val common = "模拟草稿".repeat(130)
            val page: FakeHost.(Boolean) -> Unit = { changed ->
                show(
                    text("测试会话"),
                    draft(common + if (changed) "改后的结尾" else "计划的结尾"),
                    button("发送", send, viewId = "send"),
                )
            }
            assertEquals(expected, cells(page))
        }

    @Test
    fun aNumberTheCardMasksAlikeIsNotSent() =
        runTest(timeout = 90.seconds) {
            // Synthetic Luhn-valid numbers with the same ending.
            val page: FakeHost.(Boolean) -> Unit = { changed ->
                val number = if (changed) "2000000000001111" else "4" + "1".repeat(15)
                show(text("测试会话"), draft("测试 $number"), button("发送", send, viewId = "send"))
            }
            assertEquals(expected, cells(page))
        }

    @Test
    fun aRecipientInAnotherRowOfTheSendsListIsNotSentTo() =
        runTest(timeout = 90.seconds) {
            val page: FakeHost.(Boolean) -> Unit = { changed ->
                val list =
                    node("androidx.recyclerview.widget.RecyclerView", Rect(0, 300, 1000, 1100)) {
                        isScrollable = true
                        collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
                    }.with(
                        node("android.widget.FrameLayout", Rect(0, 350, 1000, 450))
                            .with(text(if (changed) "收件人 测试乙" else "收件人 测试甲", Rect(100, 360, 900, 430))),
                        node(
                            "android.widget.FrameLayout",
                            Rect(0, 535, 1000, 675),
                        ).with(button("发送", send, viewId = "send")),
                        node("android.widget.FrameLayout", Rect(0, 870, 1000, 1030)).with(draft("同一份测试草稿")),
                    )
                show(text("批量消息"), list)
            }
            assertEquals(expected, cells(page))
        }
}
