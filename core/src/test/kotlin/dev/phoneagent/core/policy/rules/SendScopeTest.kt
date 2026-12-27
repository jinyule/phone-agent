package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.chat
import dev.phoneagent.core.policy.rules.Sends.form
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.policy.rules.Sends.list
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * What of a page binds a send (policy-rules.md §6.5): each property of an element in scope, the
 * window of the anchor, and the screens it cannot be bound on at all ([Binding.Unknown]).
 */
class SendScopeTest {
    private val send = tap("e1")
    private val changed = Refusal.CHANGED_AT_EXECUTION.verdict()

    /** [send] allowed in 自主 on [before], made on [after]. */
    private fun atExecution(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ): Verdict = atExecution(send, autonomous(before), after)

    /** The form of [Sends.form] with one more row in its list, [row]. */
    private fun formWith(
        row: UiElement,
        id: String = "s1",
    ): ScreenSnapshot {
        val page = form("收件人 测试甲", id)
        return page.copy(elements = page.elements + row.copy(parent = ElementRef("l1")))
    }

    @Test
    fun `every property of an element in scope binds the send, but not its ref, bounds or other states`() {
        val row = el("r1", "附件", ElementRole.CHECKBOX, box(0, 300, 999, 360), setOf(ElementState.CLICKABLE))
        val unbound =
            mapOf(
                "name" to row.copy(name = "附件二"),
                "value" to row.copy(value = "1"),
                "hint" to row.copy(hint = "可选"),
                "role" to row.copy(role = ElementRole.SWITCH),
                "secret" to row.copy(secret = true),
                "checked" to row.copy(states = row.states + ElementState.CHECKED),
                "selected" to row.copy(states = row.states + ElementState.SELECTED),
            )
        unbound.forEach { (property, other) ->
            assertEquals(changed, atExecution(formWith(row), formWith(other, "s9")), property)
        }
        val alike =
            mapOf(
                "ref" to row.copy(ref = ElementRef("r9")),
                "bounds" to row.copy(bounds = box(0, 310, 999, 370)),
                "other states" to row.copy(states = row.states + ElementState.FOCUSED),
            )
        alike.forEach { (property, other) ->
            assertEquals(Verdict.Allow, atExecution(formWith(row), formWith(other, "s9")), property)
        }
    }

    @Test
    fun `only the anchor's window binds the send, and every window when the anchor has none`() {
        fun twoWindows(
            other: String,
            window: Int?,
            id: String = "s1",
        ): ScreenSnapshot {
            val page = chat("明天见", id)
            val elements = page.elements.map { it.copy(window = window) }
            return page.copy(elements = elements + field("e7", hint = "备注").copy(value = other, window = 2))
        }
        assertEquals(Verdict.Allow, atExecution(twoWindows("测试甲", 1), twoWindows("测试乙", 1, "s9")))
        assertEquals(changed, atExecution(twoWindows("测试甲", null), twoWindows("测试乙", null, "s9")))
        assertEquals(changed, atExecution(twoWindows("测试甲", 2), twoWindows("测试乙", 2, "s9")))
    }

    @Test
    fun `a list that holds neither a field nor the anchor does not bind, nor does text outside lists`() {
        fun page(
            note: String,
            id: String = "s1",
        ): ScreenSnapshot =
            chat(
                "明天见",
                id,
                "张三",
                list("l2", box(0, 120, 999, 880)),
                text("m1", note, parent = "l2"),
                text("t3", "$note 的状态"),
            )
        assertEquals(Verdict.Allow, atExecution(page("测试甲"), page("测试乙", "s9")))
    }

    @Test
    fun `a page read without a draft field and not well cannot bind a send, with a draft field it can`() {
        val sparse = chat("明天见").copy(quality = TreeQuality.SPARSE)
        val empty = sparse.copy(elements = sparse.elements.filterNot { it.ref == ElementRef("e2") })
        // A send that cannot be bound asks at every level, so at execution it is not made either.
        val unverifiable = Verdict.Confirm(asked(send, empty))
        assertEquals(true, unverifiable.card.unverifiable)
        assertEquals(unverifiable, atExecution(empty, again(empty, "s9")))
        assertEquals(Verdict.Allow, atExecution(sparse, again(sparse, "s9")))
        assertEquals(unverifiable, atExecution(sparse, again(empty, "s9")))
    }

    @Test
    fun `a page beyond what the policy reads cannot bind a send`() {
        // The rules refuse such a screen before any comparison (screen.unreadable).
        val cards = Cards(Reading(PolicyTuning(maxElements = 2)))
        val page = chat("明天见")
        val intent = Sends.intentOf(send, page)
        val step = Steps.parse(send)
        assertInstanceOf(Binding.Unknown::class.java, cards.binding(step, intent, page))
        assertInstanceOf(Binding.Bound::class.java, Cards(Reading(PolicyTuning())).binding(step, intent, page))
    }

    @Test
    fun `approved, two pages that cannot bind compare by card and headings, one that can and one that cannot never`() {
        val sparse = chat("明天见").copy(quality = TreeQuality.SPARSE)
        val unbound = sparse.copy(elements = sparse.elements.filterNot { it.ref == ElementRef("e2") })
        val readWell = unbound.copy(quality = TreeQuality.GOOD)
        assertEquals(asked(send, unbound).copy(unverifiable = false), asked(send, readWell), "only the mark differs")
        // C: S' against the page the card was asked on.
        assertEquals(Verdict.Allow, judge(send, approvedIn(send, unbound, again(unbound, "s9"))))
        val askBound = Verdict.Confirm(asked(send, readWell))
        val askUnbound = Verdict.Confirm(asked(send, unbound))
        assertEquals(askBound, judge(send, approvedIn(send, unbound, again(readWell, "s9"))))
        assertEquals(askUnbound, judge(send, approvedIn(send, readWell, again(unbound, "s9"))))
        // B: the read against S'.
        val onUnbound = approvedIn(send, unbound, again(unbound, "s2"))
        val onBound = approvedIn(send, readWell, again(readWell, "s2"))
        assertEquals(Verdict.Allow, atExecution(send, onUnbound, again(unbound, "s3")))
        assertEquals(Verdict.Allow, atExecution(send, onBound, again(readWell, "s3")))
        assertEquals(askUnbound, atExecution(send, onBound, again(unbound, "s3")))
    }

    @Test
    fun `binding compares alike only what can be bound, and two unknowns only once approved with the same headings`() {
        val element = BoundElement(ElementRole.TEXT, "甲", null, null, false, false, false)
        val bound = Binding.Bound(null, emptyList(), emptyList())
        val other = Binding.Bound(null, listOf(element), emptyList())
        val unknown = Binding.Unknown(listOf(element))
        val cases =
            listOf(
                Triple(Binding.None, Binding.None, false) to true,
                Triple(bound, bound, false) to true,
                Triple(bound, other, true) to false,
                Triple(Binding.None, bound, true) to false,
                Triple(unknown, Binding.Unknown(listOf(element)), true) to true,
                Triple(unknown, Binding.Unknown(listOf(element, element)), true) to false,
                Triple(unknown, unknown, false) to false,
                Triple(unknown, bound, true) to false,
                Triple(bound, unknown, true) to false,
                Triple(Binding.None, unknown, true) to false,
            )
        val wrong = cases.filter { (args, same) -> sameSend(args.first, args.second, args.third) != same }
        assertEquals(emptyList<Any>(), wrong)
    }
}
