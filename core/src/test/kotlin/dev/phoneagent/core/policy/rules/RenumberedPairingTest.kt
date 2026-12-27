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
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.policy.rules.Sends.policy
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.RiskClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * Which element of the fresh screen the card asked again for a renumbered ref names (policy-rules.md
 * §6.3): one that cannot be told for sure from another is not paired, and a call that sent where
 * it was asked is then marked unverifiable rather than shown as another element.
 */
class RenumberedPairingTest {
    private fun card(verdict: Verdict): ConfirmCard = assertInstanceOf(Verdict.Confirm::class.java, verdict).card

    private val title = text("t1", "张三", box(0, 40, 500, 100), window = 1)

    @Test
    fun `typing into a field gone from the fresh screen is not shown as another field there`() {
        val search = field("e3", hint = "搜索", bounds = box(0, 120, 999, 180)).copy(window = 1)
        val draft = field("e2", hint = "发消息", focused = true).copy(value = "旧", window = 1)
        val planned = screen(title, search, draft, id = "s1")
        val fresh = screen(title, search.copy(ref = ElementRef("e13")), id = "s2")
        val type = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "你好", "submit" to true)
        val again = card(judge(type, approvedIn(type, planned, fresh)))
        assertEquals(true, again.unverifiable)
    }

    @Test
    fun `a send button one of two alike is not shown as the other that moved`() {
        val draft = field("e3", hint = "发消息", focused = true).copy(value = "明天见", window = 1)
        val first = el("e1", "发送", bounds = box(820, 700, 999, 760)).copy(window = 1)
        val second = el("e2", "发送", bounds = box(820, 900, 999, 960)).copy(window = 1)
        val planned = screen(title, draft, first, second, id = "s1")
        val moved = second.copy(ref = ElementRef("e9"), bounds = box(820, 880, 999, 940))
        val fresh = screen(title, draft, moved, id = "s2")
        val again = card(judge(tap("e1"), approvedIn(tap("e1"), planned, fresh)))
        assertEquals(null to true, again.target to again.unverifiable)
    }

    /** A list of chats: unnamed rows, each saying what deleting it deletes. */
    private fun rows(
        vararg rows: Pair<String, String>,
        id: String,
    ): ScreenSnapshot =
        screen(
            text("t1", "清理聊天", box(0, 40, 500, 100), window = 1),
            *rows
                .withIndex()
                .flatMap { (i, row) ->
                    val (ref, said) = row
                    val top = 300 + i * 100
                    listOf(
                        el(ref, null, bounds = box(0, top, 999, top + 100)).copy(window = 1),
                        text("x$ref", said, box(20, top + 20, 900, top + 80), window = 1, parent = ref),
                    )
                }.toTypedArray(),
            id = id,
        )

    @Test
    fun `an unnamed row is paired by what it says, not by the place another row took`() {
        val planned = rows("e5" to "删除张三", "e6" to "删除李四", id = "s1")
        // 张三's row moved down; 李四's took its place. Both numbered anew.
        val fresh = rows("e16" to "删除李四", "e15" to "删除张三", id = "s2")
        val again = card(judge(tap("e5"), approvedIn(tap("e5"), planned, fresh)))
        assertEquals("删除张三", again.target)
    }

    @Test
    fun `a call that sends nothing, its element paired, is not marked unverifiable`() {
        val planned = rows("e5" to "删除张三", id = "s1")
        val fresh = rows("e15" to "删除张三", id = "s2")
        val again = card(judge(tap("e5"), approvedIn(tap("e5"), planned, fresh)))
        assertEquals("删除张三" to false, again.target to again.unverifiable)
    }

    /** An unnamed icon (e1) in a control that says [said], over a chat with a draft. */
    private fun icon(
        ref: String,
        said: String?,
        id: String,
    ): ScreenSnapshot {
        val control = el("c1", null, bounds = box(820, 900, 999, 960)).copy(window = 1)
        val label = said?.let { listOf(text("t2", it, box(830, 910, 900, 950), window = 1, parent = "c1")) }.orEmpty()
        return screen(
            title,
            field("e2", hint = "发消息", focused = true).copy(value = "明天见", window = 1),
            control,
            *label.toTypedArray(),
            el(ref, null, ElementRole.IMAGE, box(910, 910, 990, 950), emptySet())
                .copy(window = 1, parent = control.ref),
            id = id,
        )
    }

    @Test
    fun `a send whose element pairs with one that no longer sends or says anything is marked unverifiable`() {
        val again = card(judge(tap("e1"), approvedIn(tap("e1"), icon("e1", "发送", "s1"), icon("e9", null, "s2"))))
        assertEquals(null to true, again.target to again.unverifiable)
    }

    /** A dialog saying [said] (window 2, read first) with 确定 ([ref]) over a chat with a draft. */
    private fun confirming(
        said: String,
        ref: String,
        id: String,
    ): ScreenSnapshot =
        screen(
            text("t2", said, box(100, 400, 900, 440), window = 2),
            el(ref, "确定", bounds = box(550, 560, 900, 620)).copy(window = 2),
            title,
            field("e2", hint = "发消息", focused = true).copy(value = "明天见", window = 1),
            id = id,
        )

    @Test
    fun `a send whose element pairs with one that no longer sends is marked unverifiable, though it has a label`() {
        val planned = confirming("确定发送给张三吗？", "e1", "s1")
        assertEquals("明天见", Sends.asked(tap("e1"), planned).content)
        val fresh = confirming("确定退出吗？", "e9", "s2")
        val again = card(judge(tap("e1"), approvedIn(tap("e1"), planned, fresh)))
        assertEquals("确定" to true, again.target to again.unverifiable)
    }

    @Test
    fun `a send of a tool that reaches out, paired and still sending, is not marked unverifiable without a title`() {
        val bare = { ref: String, id: String ->
            screen(
                field("e2", focused = true).copy(value = "明天见", window = 1),
                el(ref, null, bounds = box(820, 900, 999, 960)).copy(window = 1),
                id = id,
            )
        }
        val send = tap("e1")
        val planned = bare("e1", "s1")
        val fresh = bare("e9", "s2")
        val asked = policy.resolver.resolve(send, RiskClass.OUTWARD, planned)
        val first = policy.engine.evaluate(send, asked, ctx(SecurityLevel.STANDARD, planned, operated = setOf(APP)))
        val context =
            ctx(SecurityLevel.STANDARD, fresh, operated = setOf(APP))
                .copy(approved = card(first), approvedOn = JudgedRead(planned, asked))
        val again = card(policy.engine.evaluate(send, policy.resolver.resolve(send, RiskClass.OUTWARD, fresh), context))
        assertEquals(Triple(null, "明天见", false), Triple(again.target, again.content, again.unverifiable))
    }

    @Test
    fun `an element pairs by window, role, resource id, name, hint, secrecy and label, then by bounds`() {
        val old = el("e1", "发送", bounds = box(820, 900, 999, 960)).copy(window = 1, resourceId = "com.x:id/send")
        val before = screen(old)
        val moved = old.copy(ref = ElementRef("e9"), bounds = box(820, 880, 999, 940))
        assertEquals(ElementRef("e9"), Elements.paired(old, before, screen(moved))?.ref)
        val others =
            listOf(
                moved.copy(window = 2),
                moved.copy(role = ElementRole.TEXT),
                moved.copy(resourceId = "com.x:id/sent"),
                moved.copy(name = "发 送"),
                moved.copy(hint = "发送消息"),
                moved.copy(secret = true),
            )
        for (other in others) assertEquals(null, Elements.paired(old, before, screen(other)), "$other")
        // Unnamed: told by what it says.
        val row = el("e5", null, bounds = box(0, 300, 999, 400))
        val said = { ref: String, text: String -> text("t$ref", text, box(20, 320, 900, 380), parent = "e$ref") }
        val rowBefore = screen(row, said("5", "删除张三"))
        val rowAfter = { text: String -> screen(row.copy(ref = ElementRef("e15")), said("15", text)) }
        assertEquals(ElementRef("e15"), Elements.paired(row, rowBefore, rowAfter("删除张三"))?.ref)
        assertEquals(null, Elements.paired(row, rowBefore, rowAfter("删除李四")))
        // The only one alike before: the one alike where it was, else the only one alike.
        val there = old.copy(ref = ElementRef("e10"))
        assertEquals(ElementRef("e10"), Elements.paired(old, before, screen(moved, there))?.ref)
        assertEquals(null, Elements.paired(old, before, screen(moved, moved.copy(ref = ElementRef("e11")))))
        assertEquals(null, Elements.paired(old, before, screen(there, there.copy(ref = ElementRef("e11")))))
        // One of two alike before: only the one where it was, when no other was or is there.
        val twin = old.copy(ref = ElementRef("e2"), bounds = box(820, 700, 999, 760))
        val pair = screen(old, twin)
        assertEquals(ElementRef("e10"), Elements.paired(old, pair, screen(there, moved))?.ref)
        assertEquals(null, Elements.paired(old, pair, screen(moved)))
        assertEquals(null, Elements.paired(old, screen(old, old.copy(ref = ElementRef("e2"))), screen(there)))
    }
}
