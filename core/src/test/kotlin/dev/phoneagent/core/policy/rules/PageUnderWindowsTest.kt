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
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * The page a send is made over, read under the window it is made in (policy-rules.md §6.3, §6.5):
 * the screen reads windows top-most first, so whatever a window over the send says (a banner, a
 * dialog's own heading in the top band) does not stand for the chat under it. The chat's title is
 * on the card and bound with the send; a banner's text is neither.
 */
class PageUnderWindowsTest {
    private val send = tap("e1")
    private val refused = Refusal.CHANGED_AT_EXECUTION.verdict()

    /** The chat with [to] (window 1: its title and the draft); its refs end in [n]. */
    private fun chat(
        to: String,
        n: String,
        top: Int = 40,
    ): Array<UiElement> =
        arrayOf(
            text("t1$n", to, box(0, top, 500, top + 40), window = 1),
            field("e2$n", hint = "发消息", focused = true).copy(value = "明天见", window = 1),
        )

    /** A dialog (window 2) whose own heading 提示 is in the top band, over the chat. */
    private fun tall(
        to: String,
        id: String,
        n: String = "",
    ): ScreenSnapshot =
        screen(
            text("t2", "提示", box(50, 120, 950, 150), window = 2),
            text("t4", "确定要发送吗？", box(50, 300, 950, 340), window = 2),
            el("e1", "发送", bounds = box(600, 860, 950, 920)).copy(window = 2),
            *chat(to, n),
            id = id,
        )

    /** A banner saying [banner] (window 3) in the top band over a dialog (window 2) over the chat. */
    private fun bannered(
        to: String,
        id: String,
        n: String = "",
        banner: String? = "新消息通知",
    ): ScreenSnapshot =
        screen(
            *listOfNotNull(banner?.let { text("t9", it, box(0, 10, 999, 40), window = 3) }).toTypedArray(),
            text("t2", "确定发送吗？", box(100, 400, 900, 440), window = 2),
            el("b8", "取消", bounds = box(100, 560, 450, 620)).copy(window = 2),
            el("e1", "发送", bounds = box(550, 560, 900, 620)).copy(window = 2),
            *chat(to, n),
            id = id,
        )

    /** A sheet (window 2) expanded to the top, with a scrim over the whole window, over the chat. */
    private fun expanded(
        to: String,
        id: String,
        n: String = "",
    ): ScreenSnapshot =
        screen(
            el("e10", null, ElementRole.BUTTON, box(0, 0, 999, 999)).copy(window = 2),
            text("t2", "发送到", box(50, 90, 950, 130), window = 2),
            el("e1", "发送", bounds = box(600, 860, 950, 920)).copy(window = 2),
            *chat(to, n),
            id = id,
        )

    /**
     * The verdicts on [fresh] of the send asked or allowed on [planned]: the re-check once the card
     * is approved, and at execution in 自主 and in 标准 with the app's sends confirmed.
     */
    private fun paths(
        planned: ScreenSnapshot,
        fresh: ScreenSnapshot,
    ): List<Verdict> {
        val confirmed = ctx(SecurityLevel.STANDARD, planned, operated = setOf(APP), outwardConfirmed = setOf(APP))
        assertEquals(Verdict.Allow, judge(send, autonomous(planned)))
        assertEquals(Verdict.Allow, judge(send, confirmed))
        return listOf(
            judge(send, approvedIn(send, planned, fresh)),
            atExecution(send, autonomous(planned), fresh),
            atExecution(send, confirmed, fresh),
        )
    }

    private fun assertStopped(
        planned: ScreenSnapshot,
        fresh: ScreenSnapshot,
    ) {
        val (recheck, alone, confirmed) = paths(planned, fresh)
        assertInstanceOf(Verdict.Confirm::class.java, recheck)
        assertEquals(refused to refused, alone to confirmed)
    }

    @Test
    fun `a dialog whose own heading is in the top band names the chat under it, and the chat is bound`() {
        assertEquals("提示 · 张三", asked(send, tall("张三", "s1")).target)
        assertStopped(tall("张三", "s1"), tall("李四", "s2", n = "1"))
    }

    @Test
    fun `a banner over the dialog stands neither for the chat under it nor on the card`() {
        assertEquals("确定发送吗？ · 张三", asked(send, bannered("张三", "s1")).target)
        assertStopped(bannered("张三", "s1"), bannered("李四", "s2", n = "1"))
    }

    @Test
    fun `a sheet expanded to the top band names the chat under it, and the chat is bound`() {
        assertEquals("发送到 · 张三", asked(send, expanded("张三", "s1")).target)
        assertStopped(expanded("张三", "s1"), expanded("李四", "s2", n = "1"))
    }

    @Test
    fun `a banner that changes or goes, over the dialog, changes nothing of the send`() {
        val planned = bannered("张三", "s1")
        for (fresh in listOf(bannered("张三", "s2", banner = "王五：在吗"), bannered("张三", "s2", banner = null))) {
            assertEquals(listOf(Verdict.Allow, Verdict.Allow, Verdict.Allow), paths(planned, fresh))
            assertEquals(asked(send, planned), asked(send, fresh.copy(id = planned.id)))
        }
    }

    @Test
    fun `a banner over the chat a send is made in is not on its card, and its change changes nothing`() {
        val sending = { banner: String, id: String ->
            screen(
                text("t9", banner, box(0, 10, 999, 40), window = 3),
                *chat("张三", ""),
                el("e1", "发送", bounds = box(820, 900, 999, 960)).copy(window = 1),
                id = id,
            )
        }
        val planned = sending("新消息通知", "s1")
        assertEquals("张三", asked(send, planned).target)
        assertEquals(listOf(Verdict.Allow, Verdict.Allow, Verdict.Allow), paths(planned, sending("王五：在吗", "s2")))
    }

    @Test
    fun `a window between the dialog and the chat is bound, though only the chat is on the card`() {
        val shared = { sheet: String, id: String ->
            screen(
                text("t2", "确定发送吗？", box(100, 400, 900, 440), window = 2),
                el("e1", "发送", bounds = box(550, 560, 900, 620)).copy(window = 2),
                text("t3", sheet, box(0, 60, 999, 100), window = 4),
                *chat("张三", ""),
                id = id,
            )
        }
        val planned = shared("分享到", "s1")
        val fresh = shared("转发到", "s2")
        assertEquals("确定发送吗？ · 张三", asked(send, planned).target)
        assertEquals(asked(send, planned), asked(send, fresh.copy(id = planned.id)))
        assertStopped(planned, fresh)
    }

    @Test
    fun `text of no known window is bound without taking the chat's place on the card`() {
        val loose = { said: String, id: String ->
            screen(
                text("t2", "确定发送吗？", box(100, 400, 900, 440), window = 2),
                el("e1", "发送", bounds = box(550, 560, 900, 620)).copy(window = 2),
                *chat("张三", ""),
                text("t5", said, box(0, 20, 500, 50)),
                id = id,
            )
        }
        val planned = loose("工作群", "s1")
        assertEquals("确定发送吗？ · 张三", asked(send, planned).target)
        assertStopped(planned, loose("家人群", "s2"))
    }
}
