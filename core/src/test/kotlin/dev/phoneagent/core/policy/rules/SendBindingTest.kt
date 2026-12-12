package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.addressed
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.chat
import dev.phoneagent.core.policy.rules.Sends.form
import dev.phoneagent.core.policy.rules.Sends.intentOf
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.policy.rules.Sends.list
import dev.phoneagent.core.policy.rules.Sends.password
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * A send runs only bound to what it was allowed or approved on (policy-rules.md §6.5): the draft
 * as the field holds it, not as the card masks it, and the page around the send, which the card
 * shows only by its title. On each path: at execution without an approval (A), at execution with
 * one (B), and on the re-check after approval (C).
 */
class SendBindingTest {
    private val send = tap("e1")
    private val changed = Refusal.CHANGED_AT_EXECUTION.verdict()

    /** [call] allowed or approved on [before] and judged on [after], on the paths A, B and C. */
    private fun paths(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
        call: ToolCall = send,
    ): List<Verdict> =
        listOf(
            atExecution(call, autonomous(before), after),
            atExecution(call, approvedIn(call, before, again(before, "s2")), after),
            judge(call, approvedIn(call, before, after)),
        )

    /**
     * The page went from [before] to [after] with the card the same: A refuses, B and C ask again.
     * Read again unchanged, it goes through on every path.
     */
    private fun assertBound(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
        call: ToolCall = send,
    ) {
        val card = asked(call, before)
        assertEquals(card, asked(call, again(after, "s1")), "the card shows no change")
        val (a, b, c) = paths(before, after, call)
        assertEquals(changed, a, "A")
        assertEquals(Verdict.Confirm(card), b, "B")
        assertEquals(Verdict.Confirm(card), c, "C")
        assertEquals(List(3) { Verdict.Allow }, paths(before, again(before, "s3"), call))
    }

    @Test
    fun `a number the card masks alike is the draft only as the field holds it`() {
        assertBound(chat("收款卡号 6222021200091234 请转账"), chat("收款卡号 6222021200171234 请转账", "s9"))
    }

    @Test
    fun `a recipient row in the list the draft field is in is bound under the same title`() {
        assertBound(form("收件人 测试甲"), form("收件人 测试乙", "s9"))
    }

    /** A share sheet: contact rows, each with a name and a 发送 button, and the focused draft field below the list. */
    private fun share(
        first: String,
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "分享给", box(0, 40, 500, 100)),
            list("l3"),
            row("r1", "l3", box(0, 200, 999, 300)),
            text("t4", first, box(0, 200, 600, 300), parent = "r1"),
            el("e1", "发送", bounds = box(700, 200, 999, 300)).copy(parent = ElementRef("r1")),
            row("r2", "l3", box(0, 300, 999, 400)),
            text("t5", "联系人丙", box(0, 300, 600, 400), parent = "r2"),
            el("e5", "发送", bounds = box(700, 300, 999, 400)).copy(parent = ElementRef("r2")),
            field("e2", hint = "给朋友留言", focused = true).copy(value = "同一份测试草稿"),
            id = id,
        )

    /** A chat whose whole body scrolls (the outer list o1 holds the draft field), its messages in an inner list l2. */
    private fun nested(
        messages: List<String>,
        id: String = "s1",
    ): ScreenSnapshot {
        val shown =
            messages.mapIndexed { i, m -> text("m${i + 1}", m, box(0, 150 + 60 * i, 999, 200 + 60 * i), parent = "l2") }
        return screen(
            text("t1", "张三", box(0, 40, 500, 100)),
            list("o1", box(0, 110, 999, 999)),
            list("l2", box(0, 120, 999, 880)).copy(parent = ElementRef("o1")),
            *shown.toTypedArray(),
            field("e2", hint = "发消息", focused = true).copy(value = "明天见", parent = ElementRef("o1")),
            el("e1", "发送", bounds = box(820, 900, 999, 960)).copy(parent = ElementRef("o1")),
            id = id,
        )
    }

    /** Row r6 of the outer list o1 holds the inner list l5; 发送 is in its row c1, with the name [name]. */
    private fun rowInRow(
        name: String,
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "分享给", box(0, 40, 500, 100)),
            list("o1", box(0, 110, 999, 800)),
            row("r6", "o1", box(0, 120, 999, 400)),
            list("l5", box(0, 150, 999, 380)).copy(parent = ElementRef("r6")),
            row("c1", "l5", box(0, 150, 999, 260)),
            text("t7", name, box(0, 150, 600, 260), parent = "c1"),
            el("e1", "发送", bounds = box(700, 150, 999, 260)).copy(parent = ElementRef("c1")),
            field("e2", hint = "给朋友留言", focused = true).copy(value = "同一份测试草稿"),
            id = id,
        )

    private fun row(
        ref: String,
        list: String,
        bounds: Bounds,
    ): UiElement = el(ref, null, ElementRole.CONTAINER, bounds, emptySet()).copy(parent = ElementRef(list))

    @Test
    fun `the row of a list the send is in is bound, a draft field outside the list notwithstanding`() {
        assertBound(share("联系人甲"), share("联系人乙", "s9"))
    }

    @Test
    fun `the send's row in a list inside a row of another list is bound`() {
        assertBound(rowInRow("联系人甲"), rowInRow("联系人乙", "s9"))
    }

    /**
     * A form laid out as the list o1: the [recipient] in a row of it, the draft field in a list of
     * its own (l2) in another row (an attachment strip, a nested scroller), 发送 below the list.
     */
    private fun nestedForm(
        recipient: String,
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "批量消息", box(0, 40, 500, 100)),
            list("o1", box(0, 110, 999, 880)),
            text("t2", recipient, box(0, 200, 999, 260), parent = "o1"),
            list("l2", box(0, 500, 999, 700)).copy(parent = ElementRef("o1")),
            field("e2", hint = "发消息", focused = true, bounds = box(0, 600, 999, 660))
                .copy(value = "同一份测试草稿", parent = ElementRef("l2")),
            el("e1", "发送", bounds = box(820, 900, 999, 960)),
            id = id,
        )

    @Test
    fun `a row of a list that holds the draft field in a list inside it is bound`() {
        assertBound(nestedForm("收件人 测试甲"), nestedForm("收件人 测试乙", "s9"))
    }

    @Test
    fun `a list inside the list a draft field is in, holding neither, is not bound`() {
        assertEquals(List(3) { Verdict.Allow }, paths(nested(listOf("在吗")), nested(listOf("在吗", "几点"), "s9")))
    }

    @Test
    fun `a recipient field is bound with its value`() {
        assertBound(addressed("测试甲"), addressed("测试乙", "s9"))
    }

    @Test
    fun `a password field is bound as itself, not by a value it does not show`() {
        assertBound(password("新密码"), password("原密码", "s9"))
    }

    @Test
    fun `typing that appends is bound to what the field will hold`() {
        val type =
            call("phone_type", "screen" to "s1", "ref" to "e2", "text" to " 请转账", "submit" to true, "append" to true)
        assertBound(chat("收款卡号 6222021200091234"), chat("收款卡号 6222021200171234", "s9"), type)
    }

    @Test
    fun `typing that replaces the text is not bound to the text it replaces`() {
        val type = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        assertEquals(List(3) { Verdict.Allow }, paths(chat("旧的草稿一"), chat("旧的草稿二", "s9"), type))
    }

    @Test
    fun `changing a password goes on as before`() {
        val page = password()
        val verdicts = SecurityLevel.entries.associateWith { judge(send, ctx(it, page, operated = setOf(APP))) }
        val cautious = assertInstanceOf(Verdict.Confirm::class.java, verdicts[SecurityLevel.CAUTIOUS])
        assertEquals("修改密码", cautious.card.target)
        assertInstanceOf(Verdict.Confirm::class.java, verdicts[SecurityLevel.STANDARD])
        assertEquals(Verdict.Allow, verdicts[SecurityLevel.AUTONOMOUS])
        assertEquals(List(3) { Verdict.Allow }, paths(page, again(page, "s9")))
    }

    @Test
    fun `logging in is handed over and the next step after a password is no send, as before`() {
        val login =
            screen(
                text("t1", "账号登录", box(0, 40, 500, 100)),
                Fx.field("e2", hint = "手机号").copy(value = "13800000000"),
                Fx.field("e3", hint = "密码", secret = true, focused = true, bounds = box(0, 500, 800, 560)),
                el("e1", "登录", bounds = box(100, 700, 900, 760)),
            )
        val next =
            screen(
                text("t1", "输入密码", box(0, 40, 500, 100)),
                Fx.field("e3", hint = "密码", secret = true, focused = true, bounds = box(0, 500, 800, 560)),
                el("e1", "下一步", bounds = box(100, 700, 900, 760)),
            )
        SecurityLevel.entries.forEach { level ->
            val handOff = judge(send, ctx(level, login, operated = setOf(APP)))
            assertEquals(HandoffKind.LOGIN, assertInstanceOf(Verdict.HandOff::class.java, handOff, "$level").kind)
            assertEquals(Verdict.Allow, judge(send, ctx(level, next, operated = setOf(APP))), "$level")
        }
    }

    @Test
    fun `a new message in the conversation does not unbind the send`() {
        fun withMessages(
            id: String,
            vararg messages: String,
        ): ScreenSnapshot {
            val shown =
                messages.mapIndexed { i, m ->
                    text("m${i + 1}", m, box(0, 150 + 60 * i, 999, 200 + 60 * i), parent = "l2")
                }
            return chat("明天见", id, "张三", list("l2", box(0, 120, 999, 880)), *shown.toTypedArray())
        }
        assertEquals(List(3) { Verdict.Allow }, paths(withMessages("s1", "在吗"), withMessages("s9", "在吗", "明天几点")))
    }

    @Test
    fun `a status under the title and a count on the back button change without unbinding the send`() {
        fun header(
            status: String,
            unread: String,
            id: String,
        ): ScreenSnapshot =
            chat(
                "明天见",
                id,
                "张三",
                text("t3", status, box(0, 100, 500, 130)),
                el("b1", unread, bounds = box(0, 40, 80, 100)),
            )
        val point = call("phone_tap", "screen" to "s1", "x" to 900, "y" to 930)
        for (call in listOf(send, point)) {
            val before = header("在线", "返回(3)", "s1")
            assertEquals(List(3) { Verdict.Allow }, paths(before, header("正在输入…", "返回(3)", "s9"), call))
            assertEquals(List(3) { Verdict.Allow }, paths(before, header("在线", "返回(4)", "s9"), call))
        }
    }

    @Test
    fun `an approval without the screen it was asked on holds only for a call that sends nothing`() {
        val page = chat("明天见")
        val unplaced =
            ctx(SecurityLevel.STANDARD, again(page, "s2"), operated = setOf(APP)).copy(approved = asked(send, page))
        assertEquals(Verdict.Confirm(asked(send, page)), judge(send, unplaced))
        val noScreen = unplaced.copy(approvedOn = JudgedRead(null, intentOf(send, page)))
        assertEquals(Verdict.Confirm(asked(send, page)), judge(send, noScreen))

        val album = screen(text("t1", "相册", box(0, 40, 500, 100)), el("e1", "删除", bounds = box(820, 900, 999, 960)))
        val delete =
            ctx(SecurityLevel.STANDARD, again(album, "s2"), operated = setOf(APP)).copy(approved = asked(send, album))
        assertEquals(Verdict.Allow, judge(send, delete))
    }

    @Test
    fun `at execution the read is bound to the screen the call was allowed on, not the one its card was asked on`() {
        val planned = chat("收款卡号 6222021200091234 请转账")
        val fresh = chat("收款卡号 6222021200171234 请转账", "s2")
        val allowed =
            ctx(SecurityLevel.STANDARD, fresh, operated = setOf(APP))
                .copy(approved = asked(send, planned), approvedOn = JudgedRead(planned, intentOf(send, planned)))

        assertEquals(Verdict.Allow, atExecution(send, allowed, again(fresh, "s3")))
        assertEquals(Verdict.Confirm(asked(send, planned)), atExecution(send, allowed, again(planned, "s3")))
    }

    @Test
    fun `only the elements of a row in the list the anchor is in bind the send`() {
        fun greet(
            first: String,
            second: String,
            id: String = "s1",
        ): ScreenSnapshot =
            screen(
                text("t1", "附近的人", box(0, 40, 500, 100)),
                list("l3"),
                el("r1", null, ElementRole.CONTAINER, box(0, 200, 999, 300), emptySet())
                    .copy(parent = ElementRef("l3")),
                text("t4", first, box(0, 200, 600, 300), parent = "r1"),
                el("e1", "打招呼", bounds = box(700, 200, 999, 300)).copy(parent = ElementRef("r1")),
                el("r2", null, ElementRole.CONTAINER, box(0, 300, 999, 400), emptySet())
                    .copy(parent = ElementRef("l3")),
                text("t5", second, box(0, 300, 600, 400), parent = "r2"),
                el("e5", "打招呼", bounds = box(700, 300, 999, 400)).copy(parent = ElementRef("r2")),
                id = id,
            )
        assertBound(greet("测试甲", "测试乙"), greet("测试丙", "测试乙", "s9"))
        assertEquals(List(3) { Verdict.Allow }, paths(greet("测试甲", "测试乙"), greet("测试甲", "测试丁", "s9")))
    }
}
