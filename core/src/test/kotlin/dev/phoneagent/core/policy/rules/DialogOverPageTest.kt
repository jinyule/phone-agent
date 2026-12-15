package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ScreenSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * A send confirmed in a dialog with a heading of its own ("确定发送吗？", "提示") over a chat
 * (policy-rules.md §6.3, §6.5): the dialog's heading says nothing of whom the draft goes to, the
 * chat's title does. The card names both, and the send is bound to the chat's title, so a chat
 * that changed to another person under the same dialog is asked again after an approval and
 * refused when made without one.
 */
class DialogOverPageTest {
    private val send = tap("e1")

    /**
     * A dialog headed [heading] (window 2: 取消 and 发送, e1) over a chat with [to] (window 1: its
     * title and the draft), read top-most first. The chat's refs end in [n]: a changed label
     * numbers them anew.
     */
    private fun dialog(
        to: String,
        heading: String,
        id: String,
        n: String = "",
    ): ScreenSnapshot =
        screen(
            text("t2", heading, box(100, 400, 900, 440), window = 2),
            el("b8", "取消", bounds = box(100, 560, 450, 620)).copy(window = 2),
            el("e1", "发送", bounds = box(550, 560, 900, 620)).copy(window = 2),
            text("t1$n", to, box(0, 40, 500, 100), window = 1),
            field("e2$n", hint = "发消息", focused = true).copy(value = "明天见", window = 1),
            id = id,
        )

    private fun card(verdict: Verdict): ConfirmCard = assertInstanceOf(Verdict.Confirm::class.java, verdict).card

    @Test
    fun `a send in a dialog with a heading of its own over a chat names the chat too`() {
        for (heading in listOf("确定发送吗？", "提示", "确认发送")) {
            val card = asked(send, dialog("张三", heading, "s1"))
            assertEquals("$heading · 张三" to "明天见", card.target to card.content, heading)
        }
        // The same words in both windows are said once.
        assertEquals("张三", asked(send, dialog("张三", "张三", "s1")).target)
    }

    @Test
    fun `the chat under the dialog changed to another person after the approval is asked again`() {
        val planned = dialog("张三", "确定发送吗？", "s1")
        val fresh = dialog("李四", "确定发送吗？", "s2", n = "1")
        for (level in listOf(SecurityLevel.STANDARD, SecurityLevel.CAUTIOUS)) {
            val again = card(judge(send, approvedIn(send, planned, fresh, level)))
            assertEquals("确定发送吗？ · 李四", again.target, "$level")
        }
    }

    @Test
    fun `made without an approval, a send whose chat changed to another person under the dialog is refused`() {
        val planned = dialog("张三", "确认发送", "s1")
        val fresh = dialog("李四", "确认发送", "s2", n = "1")
        val refused = Refusal.CHANGED_AT_EXECUTION.verdict()
        val allowed = autonomous(planned)
        assertEquals(Verdict.Allow, judge(send, allowed))
        assertEquals(refused, atExecution(send, allowed, fresh))
        // 标准, with the app's sends already confirmed.
        val confirmed = ctx(SecurityLevel.STANDARD, planned, operated = setOf(APP), outwardConfirmed = setOf(APP))
        assertEquals(Verdict.Allow, judge(send, confirmed))
        assertEquals(refused, atExecution(send, confirmed, fresh))
    }

    @Test
    fun `the chat's title is bound past what the card shows of it`() {
        // A title the port cut: the same words on the card, another text past the cut.
        val cut = { digest: String, id: String ->
            dialog("张三", "提示", id).copy(cut = mapOf(ElementRef("t1") to CutText(name = digest)))
        }
        val planned = cut("d1", "s1")
        val fresh = cut("d2", "s2")
        assertEquals(asked(send, planned), asked(send, cut("d2", "s1")))
        assertEquals("提示 · 张三", card(judge(send, approvedIn(send, planned, fresh))).target)
        val allowed = autonomous(planned)
        assertEquals(Refusal.CHANGED_AT_EXECUTION.verdict(), atExecution(send, allowed, fresh))
        // The same cut on both: let through.
        assertEquals(Verdict.Allow, judge(send, approvedIn(send, planned, cut("d1", "s2"))))
        assertEquals(Verdict.Allow, atExecution(send, allowed, cut("d1", "s2")))
    }
}
