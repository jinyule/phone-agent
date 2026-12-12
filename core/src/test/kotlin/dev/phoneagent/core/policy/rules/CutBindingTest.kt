package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.chat
import dev.phoneagent.core.policy.rules.Sends.form
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * What the screen port cut binds a send by the digests it gave ([ScreenSnapshot.cut]), and a send
 * whose window it read in part ([ScreenSnapshot.partialWindows]; any window, when no sure draft
 * field is found: none, or only one taken for being the only field read) cannot be bound
 * (policy-rules.md §6.5). On each path: at execution without an approval (A), at execution with
 * one (B), and on the re-check after approval (C).
 */
class CutBindingTest {
    private val send = tap("e1")
    private val changed = Refusal.CHANGED_AT_EXECUTION.verdict()

    /** A draft as the port shows one it cut: its first 500 characters and an ellipsis. */
    private val shown = "测试草稿".repeat(125) + "…"

    /** [Sends.chat] with the draft [shown], its whole text digested as [value] (none: not cut). */
    private fun cutChat(
        value: String?,
        id: String = "s1",
        name: String? = null,
    ): ScreenSnapshot {
        val page = chat(shown, id)
        val cut = if (value == null && name == null) emptyMap() else mapOf(ElementRef("e2") to CutText(name, value))
        return page.copy(cut = cut)
    }

    /** [Sends.form] with a recipient row cut, its whole label digested as [name]. */
    private fun cutForm(
        name: String,
        id: String = "s1",
    ): ScreenSnapshot =
        form("收件人 " + "测试甲".repeat(170) + "…", id).copy(
            cut =
                mapOf(ElementRef("t2") to CutText(name = name)),
        )

    /** [page] with every element in window 1 and the windows [partial] read in part. */
    private fun windowed(
        page: ScreenSnapshot,
        partial: Set<Int>,
        window: Int? = 1,
    ): ScreenSnapshot = page.copy(elements = page.elements.map { it.copy(window = window) }, partialWindows = partial)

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

    private fun card(verdict: Verdict): ConfirmCard = assertInstanceOf(Verdict.Confirm::class.java, verdict).card

    /** [call] judged on [page] in 自主, without an approval. */
    private fun unasked(
        page: ScreenSnapshot,
        call: ToolCall = send,
    ): Verdict = judge(call, ctx(SecurityLevel.AUTONOMOUS, page, operated = setOf(APP)))

    /**
     * [Sends.chat] with the send button e1 and the title in window 1 and the draft field e2 in
     * window 2 (no draft field, without [field]; not focused, without [focused]), the windows
     * [partial] read in part.
     */
    private fun apart(
        partial: Set<Int>,
        field: Boolean = true,
        focused: Boolean = true,
    ): ScreenSnapshot {
        val page = chat("明天见")
        val e2 = ElementRef("e2")
        val elements =
            page.elements
                .filter { field || it.ref != e2 }
                .map { it.copy(window = if (it.ref == e2) 2 else 1) }
                .map { if (focused || it.ref != e2) it else it.copy(states = it.states - ElementState.FOCUSED) }
        return page.copy(elements = elements, partialWindows = partial)
    }

    /** [Sends.chat] all in window 1, its only field not focused, the windows [partial] read in part. */
    private fun unfocused(partial: Set<Int>): ScreenSnapshot = windowed(apart(emptySet(), focused = false), partial)

    @Test
    fun `a draft that differs only past the cut is another draft, and one with the same digest the same`() {
        assertBound(cutChat("d1"), cutChat("d2", "s9"))
        assertEquals(List(3) { Verdict.Allow }, paths(cutChat("d1"), cutChat("d1", "s9")))
    }

    @Test
    fun `a draft cut on one screen and not on the other is another draft`() {
        assertBound(cutChat("d1"), cutChat(null, "s9"))
        assertBound(cutChat(null), cutChat("d1", "s9"))
    }

    @Test
    fun `a recipient row whose label differs only past the cut is another recipient`() {
        assertBound(cutForm("n1"), cutForm("n2", "s9"))
    }

    @Test
    fun `a field's name cut binds the send as its value does`() {
        assertBound(cutChat(null, name = "n1"), cutChat(null, "s9", name = "n2"))
    }

    @Test
    fun `typing after a cut draft keeps its digest, typing over it keeps only its name's`() {
        val append =
            call(
                "phone_type",
                "screen" to "s1",
                "ref" to "e2",
                "text" to " 请回复",
                "submit" to true,
                "append" to true,
            )
        assertBound(cutChat("d1"), cutChat("d2", "s9"), append)
        val over = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        assertEquals(List(3) { Verdict.Allow }, paths(cutChat("d1"), cutChat("d2", "s9"), over))
        assertEquals(List(3) { Verdict.Allow }, paths(cutChat("d1"), cutChat(null, "s9"), over))
        assertBound(cutChat("d1", name = "n1"), cutChat("d1", "s9", name = "n2"), over)
    }

    @Test
    fun `a send whose window was read in part cannot be bound, and one in another window can`() {
        val autonomous = { page: ScreenSnapshot ->
            judge(send, ctx(SecurityLevel.AUTONOMOUS, page, operated = setOf(APP)))
        }
        val partial = windowed(chat("明天见"), setOf(1))
        assertEquals(true to ConfirmReason.OUTWARD, card(autonomous(partial)).let { it.unverifiable to it.reason })
        assertEquals(Verdict.Allow, autonomous(windowed(chat("明天见"), setOf(2))))
        assertEquals(Verdict.Allow, autonomous(windowed(chat("明天见"), emptySet())))
        // A send whose window is not known is bound by every window: any read in part.
        assertEquals(true, card(autonomous(windowed(chat("明天见"), setOf(2), window = null))).unverifiable)
        assertEquals(Verdict.Allow, autonomous(windowed(chat("明天见"), emptySet(), window = null)))
    }

    @Test
    fun `a send allowed on a page read whole is not made, nor let through, once its window is read in part`() {
        val whole = windowed(chat("明天见"), emptySet())
        val partial = windowed(chat("明天见", "s9"), setOf(1))
        val unverifiable = Verdict.Confirm(asked(send, again(partial, "s1")))
        assertEquals(true, unverifiable.card.unverifiable)
        assertEquals(listOf(unverifiable, unverifiable, unverifiable), paths(whole, partial))
        // Approved where it could not be bound, it runs while both screens stay so.
        val asked = again(partial, "s1")
        val approved = approvedIn(send, asked, again(partial, "s2"))
        assertEquals(Verdict.Allow, judge(send, approved))
        assertEquals(Verdict.Allow, atExecution(send, approved, again(partial, "s3")))
    }

    @Test
    fun `the window read in part that counts is the send's, not the draft field's`() {
        assertEquals(true, card(unasked(apart(setOf(1)))).unverifiable)
        assertEquals(Verdict.Allow, unasked(apart(setOf(2))))
        assertEquals(Verdict.Allow, unasked(apart(emptySet())))
    }

    @Test
    fun `with no draft field found, any window read in part leaves the send unbound`() {
        // A send in a dialog read whole over a page read in part: the draft may be in what was not read.
        assertEquals(true, card(unasked(apart(setOf(2), field = false))).unverifiable)
        assertEquals(true, card(unasked(apart(setOf(3), field = false))).unverifiable)
        // The send's own window counts too: the draft may be past the budget in it.
        assertEquals(true, card(unasked(apart(setOf(1), field = false))).unverifiable)
        assertEquals(Verdict.Allow, unasked(apart(emptySet(), field = false)))
        // With the draft field found, only the send's window counts.
        assertEquals(Verdict.Allow, unasked(apart(setOf(3))))
    }

    @Test
    fun `a field taken for being the only one read is no draft field found`() {
        // An unfocused field read in part of a page may stand before the draft field the port did not read.
        assertEquals(true, card(unasked(apart(setOf(2), focused = false))).unverifiable)
        assertEquals(true, card(unasked(apart(setOf(3), focused = false))).unverifiable)
        assertEquals(Verdict.Allow, unasked(apart(emptySet(), focused = false)))
        // A focused field is the draft field: only the send's window counts.
        assertEquals(Verdict.Allow, unasked(apart(setOf(2))))
        // So is the field typed into by ref, focused or not: only its window counts.
        val typing = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        assertEquals(Verdict.Allow, unasked(apart(setOf(1), focused = false), typing))
        assertEquals(true, card(unasked(apart(setOf(2), focused = false), typing)).unverifiable)
    }

    @Test
    fun `typing without a ref into the only field read, not focused, is no sure draft field`() {
        // Without a ref the target is the focused field, else the only field read: a guess.
        val typing = call("phone_type", "screen" to "s1", "text" to "明天见", "submit" to true)
        assertEquals(true, card(unasked(apart(setOf(3), focused = false), typing)).unverifiable)
        assertEquals(true, card(unasked(apart(setOf(1), focused = false), typing)).unverifiable)
        assertEquals(Verdict.Allow, unasked(apart(emptySet(), focused = false), typing))
        // A focused target is the draft field: only its window counts.
        assertEquals(Verdict.Allow, unasked(apart(setOf(3)), typing))
        assertEquals(Verdict.Allow, unasked(apart(setOf(1)), typing))
    }

    @Test
    fun `the only field read in the send's own window is no sure draft field either`() {
        assertEquals(true, card(unasked(unfocused(setOf(2)))).unverifiable)
        assertEquals(Verdict.Allow, unasked(unfocused(emptySet())))
        // Focus on what is no field makes no field the draft field.
        val page = unfocused(setOf(2))
        val more = el("e9", "更多").let { it.copy(states = it.states + ElementState.FOCUSED, window = 1) }
        assertEquals(true, card(unasked(page.copy(elements = page.elements + more))).unverifiable)
    }

    @Test
    fun `typing into a field whose window is not known leaves the send unbound by any window read in part`() {
        val typing = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        assertEquals(true, card(unasked(windowed(chat("", "s1"), setOf(2), window = null), typing)).unverifiable)
        assertEquals(Verdict.Allow, unasked(windowed(chat("", "s1"), emptySet(), window = null), typing))
    }

    @Test
    fun `on a screen not read well, the only field read, not focused, is no sure draft field`() {
        // Over a canvas the only field read may be a search or an address field, the draft in pixels.
        val page = unfocused(emptySet())
        assertEquals(Verdict.Allow, unasked(page))
        assertEquals(true, card(unasked(page.copy(quality = TreeQuality.SPARSE))).unverifiable)
        assertEquals(true, card(unasked(page.copy(quality = TreeQuality.EMPTY))).unverifiable)
        // A focused field is the draft field there too.
        assertEquals(Verdict.Allow, unasked(windowed(chat("明天见"), emptySet()).copy(quality = TreeQuality.SPARSE)))
    }

    @Test
    fun `on a screen not read well, the field typed into by ref is the draft field, focused or not`() {
        val typing = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        val page = unfocused(emptySet()).copy(quality = TreeQuality.SPARSE)
        assertEquals(Verdict.Allow, unasked(page, typing))
        assertEquals(Verdict.Allow, atExecution(typing, autonomous(page), again(page, "s2")))
    }

    @Test
    fun `typing with a submit into a field of a window read in part cannot be bound`() {
        val typing = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        val page = { partial: Set<Int>, id: String -> windowed(chat("", id), partial) }
        assertEquals(true, card(unasked(page(setOf(1), "s1"), typing)).unverifiable)
        assertEquals(Verdict.Allow, unasked(page(setOf(2), "s1"), typing))
        assertEquals(Verdict.Allow, unasked(page(emptySet(), "s1"), typing))
        // Allowed on the page read whole, it is not made once the field's window is read in part.
        val executed = atExecution(typing, autonomous(page(emptySet(), "s1")), page(setOf(1), "s9"))
        assertEquals(true, card(executed).unverifiable)
    }
}
