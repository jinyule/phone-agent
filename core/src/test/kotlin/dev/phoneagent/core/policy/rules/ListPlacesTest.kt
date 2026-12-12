package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.form
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ListRow
import dev.phoneagent.core.ports.ScreenSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Which lists and rows an element is in is what the port gave ([ScreenSnapshot.lists]), whatever
 * the snapshot shows of them; without it, what the elements' parents say (policy-rules.md §6.5).
 * On each path: at execution without an approval (A), at execution with one (B), and on the
 * re-check after approval (C).
 */
class ListPlacesTest {
    private val send = tap("e1")
    private val changed = Refusal.CHANGED_AT_EXECUTION.verdict()

    /** [call] allowed or approved on [before] and judged on [after], on the paths A, B and C. */
    private fun paths(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ): List<Verdict> =
        listOf(
            atExecution(send, autonomous(before), after),
            atExecution(send, approvedIn(send, before, again(before, "s2")), after),
            judge(send, approvedIn(send, before, after)),
        )

    /** The send is bound by what changed from [before] to [after]: A refuses, B and C ask again. */
    private fun assertBound(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ) {
        val card = asked(send, before)
        assertEquals(card, asked(send, again(after, "s1")), "the card shows no change")
        assertEquals(listOf(changed, Verdict.Confirm(card), Verdict.Confirm(card)), paths(before, after))
        assertEquals(List(3) { Verdict.Allow }, paths(before, again(before, "s3")))
    }

    /** The send is not bound by what changed from [before] to [after]: it goes through on every path. */
    private fun assertNotBound(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ) {
        assertEquals(asked(send, before), asked(send, again(after, "s1")), "the card shows no change")
        assertEquals(List(3) { Verdict.Allow }, paths(before, after))
    }

    /**
     * [Sends.form] as a brief read shows it, without its list (l1) and so without parents, and
     * with the port's [lists]: the list's node 1, its rows 2 (the recipient), 3 (the draft field)
     * and 4 (the send button).
     */
    private fun briefForm(
        recipient: String,
        id: String = "s1",
        lists: Map<ElementRef, List<ListRow>>? = formRows,
    ): ScreenSnapshot {
        val full = form(recipient, id)
        val elements = full.elements.filter { it.ref != ElementRef("l1") }.map { it.copy(parent = null) }
        return full.copy(elements = elements, lists = lists)
    }

    private val formRows =
        mapOf(
            ElementRef("t2") to listOf(ListRow(1, 2)),
            ElementRef("e2") to listOf(ListRow(1, 3)),
            ElementRef("e1") to listOf(ListRow(1, 4)),
        )

    /**
     * A contact list as a brief read shows it: no list, no rows, the names and send buttons; the
     * port's lists put [first] and the send button e1 in row 10 of the list (node 1), 联系人丙 and
     * e3 in row 11. The draft field is below the list.
     */
    private fun contacts(
        first: String,
        other: String = "联系人丙",
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "分享给", box(0, 40, 500, 100)),
            text("t2", first, box(0, 200, 600, 260)),
            el("e1", "发送", bounds = box(700, 200, 999, 260)),
            text("t3", other, box(0, 300, 600, 360)),
            el("e3", "发送", bounds = box(700, 300, 999, 360)),
            field("e2", hint = "发消息", focused = true, bounds = box(0, 900, 999, 960)).copy(value = "同一份测试草稿"),
            id = id,
        ).copy(
            lists =
                mapOf(
                    ElementRef("t2") to listOf(ListRow(1, 10)),
                    ElementRef("e1") to listOf(ListRow(1, 10)),
                    ElementRef("t3") to listOf(ListRow(1, 11)),
                    ElementRef("e3") to listOf(ListRow(1, 11)),
                ),
        )

    @Test
    fun `a form row the read leaves out of its parents is bound by the port's lists`() {
        assertBound(briefForm("收件人 测试甲"), briefForm("收件人 测试乙", "s9"))
    }

    @Test
    fun `without the port's lists, the parents say which lists an element is in`() {
        assertNotBound(briefForm("收件人 测试甲", lists = null), briefForm("收件人 测试乙", "s9", lists = null))
        assertBound(form("收件人 测试甲"), form("收件人 测试乙", "s9"))
    }

    @Test
    fun `the port's lists stand over the parents`() {
        val alone = emptyMap<ElementRef, List<ListRow>>()
        assertNotBound(form("收件人 测试甲").copy(lists = alone), form("收件人 测试乙", "s9").copy(lists = alone))
    }

    /**
     * As a brief read shows it: a name [name] and 发送 in row 4 of the list 3, itself in row 2 of
     * the list 1; the name [other] in another row of the outer list; the draft field below both.
     */
    private fun rowInRow(
        name: String,
        id: String = "s1",
        other: String = "联系人丙",
    ): ScreenSnapshot =
        screen(
            text("t1", "分享给", box(0, 40, 500, 100)),
            text("t7", name, box(0, 150, 600, 260)),
            el("e1", "发送", bounds = box(700, 150, 999, 260)),
            text("t8", other, box(0, 450, 600, 560)),
            field("e2", hint = "给朋友留言", focused = true, bounds = box(0, 900, 999, 960)).copy(value = "同一份测试草稿"),
            id = id,
        ).copy(
            lists =
                mapOf(
                    ElementRef("t7") to listOf(ListRow(1, 2), ListRow(3, 4)),
                    ElementRef("e1") to listOf(ListRow(1, 2), ListRow(3, 4)),
                    ElementRef("t8") to listOf(ListRow(1, 5)),
                ),
        )

    @Test
    fun `the send's row in a list inside a row of another list, as the port gives it, is bound and no other`() {
        assertBound(rowInRow("联系人甲"), rowInRow("联系人乙", "s9"))
        assertNotBound(rowInRow("联系人甲"), rowInRow("联系人甲", "s9", "联系人丁"))
    }

    @Test
    fun `in a list without a field, the anchor's row is bound and another row is not`() {
        assertBound(contacts("联系人甲"), contacts("联系人乙", id = "s9"))
        assertNotBound(contacts("联系人甲"), contacts("联系人甲", "联系人丁", "s9"))
    }
}
