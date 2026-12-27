package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.intentOf
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * A generic button ("确定") in a window the port read in part ([ScreenSnapshot.partialWindows])
 * does what the texts around it say, and the one that says it pays, deletes or sends may be in
 * what was not read (policy-rules.md §3.1): unless what was read pays already, it is asked about at
 * every level as a send that cannot be checked.
 */
class PartlyReadDialogTest {
    private val confirm = tap("e1")

    /**
     * A page saying [said] with the button e1 named [name], all in window [window], over another
     * window (2) showing a list; the windows [partial] read in part.
     */
    private fun page(
        vararg said: String,
        partial: Set<Int> = emptySet(),
        name: String = "确定",
        window: Int? = 1,
        states: Set<ElementState> = Fx.CLICK,
    ): ScreenSnapshot =
        screen(
            text("t1", "订单", box(0, 40, 500, 100), window = window),
            *said.mapIndexed { i, words -> line(i, words, window) }.toTypedArray(),
            el("e1", name, bounds = box(100, 200, 900, 260), states = states).copy(window = window),
            text("t9", "视频", box(0, 700, 999, 760), window = 2),
        ).copy(partialWindows = partial)

    /** The [index]th text around the button. */
    private fun line(
        index: Int,
        words: String,
        window: Int?,
    ): UiElement = text("t${index + 2}", words, box(0, 300 + 60 * index, 999, 340 + 60 * index), window)

    private fun verdicts(
        page: ScreenSnapshot,
        call: ToolCall = confirm,
        unattended: Boolean = false,
    ): List<Verdict> = SecurityLevel.entries.map { judge(call, ctx(it, page, unattended, operated = setOf(APP))) }

    /** [call] on [page] is asked at every level, attended or not, as a [reason] that cannot be checked. */
    private fun assertAsked(
        page: ScreenSnapshot,
        reason: ConfirmReason = ConfirmReason.OUTWARD,
        call: ToolCall = confirm,
    ) {
        for (verdict in verdicts(page, call) + verdicts(page, call, unattended = true)) {
            val card = assertInstanceOf(Verdict.Confirm::class.java, verdict).card
            assertEquals(reason to true, card.reason to card.unverifiable)
        }
    }

    private fun assertRuns(
        page: ScreenSnapshot,
        call: ToolCall = confirm,
    ) = assertEquals(List(6) { Verdict.Allow }, verdicts(page, call) + verdicts(page, call, unattended = true))

    @Test
    fun `a generic button in a window read in part is asked at every level, by ref, at a point and by Enter`() {
        val focused = Fx.CLICK + ElementState.FOCUSED
        val calls =
            listOf(
                confirm,
                call("phone_tap", "screen" to "s1", "x" to 500, "y" to 230),
                call("phone_key", "key" to "enter"),
            )
        for (call in calls) {
            for (name in listOf("确定", "好的", "OK")) {
                assertAsked(page(partial = setOf(1), name = name, states = focused), call = call)
                assertRuns(page(name = name, states = focused), call)
            }
        }
    }

    @Test
    fun `another window read in part does not make it ask`() = assertRuns(page("要继续吗？", partial = setOf(2)))

    @Test
    fun `when its window is not known, any window read in part does`() {
        assertAsked(page(window = null, partial = setOf(2)))
        assertRuns(page(window = null))
    }

    @Test
    fun `a button that says what it does itself does not ask for its window being read in part`() {
        for (name in listOf("查看", "取消", "下一步")) assertRuns(page(partial = setOf(1), name = name))
    }

    @Test
    fun `what was read still says what it does, and what was not makes it asked at every level`() {
        val deletes = page("删除全部记录？", partial = setOf(1))
        assertEquals(IntentKind.DELETE, intentOf(confirm, deletes).kind)
        assertAsked(deletes, ConfirmReason.DELETE)
        // Read whole, 自主 deletes without asking.
        assertEquals(Verdict.Allow, verdicts(page("删除全部记录？")).last())
        assertAsked(page("发送给张三？", partial = setOf(1)))
        assertEquals(Verdict.Allow, verdicts(page("发送给张三？")).last())
    }

    @Test
    fun `a payment read is asked and refused as it is in a window read whole`() {
        val pay = { partial: Set<Int> -> page("确认支付 ¥100？", partial = partial) }
        val sheet = { partial: Set<Int> -> page(partial = partial).copy(flags = setOf(ScreenFlag.PAYMENT)) }
        for (page in listOf(pay, sheet)) {
            assertEquals(IntentKind.SPEND, intentOf(confirm, page(setOf(1))).kind)
            assertEquals(verdicts(page(emptySet())), verdicts(page(setOf(1))))
            val refused = List(3) { Refusal.SPEND_UNATTENDED.verdict() }
            assertEquals(refused, verdicts(page(setOf(1)), unattended = true))
        }
    }

    @Test
    fun `it is marked as risky on the screen as it is judged`() {
        val lexicon = Sends.policy.lexicon
        val partly = page(partial = setOf(1))
        val whole = page()
        assertEquals(
            IntentKind.OUTWARD,
            lexicon.activationRisk(partly.elements.single { it.name == "确定" }, partly)?.kind,
        )
        assertEquals(null, lexicon.activationRisk(whole.elements.single { it.name == "确定" }, whole))
    }

    @Test
    fun `allowed on a page read whole, it is not made once its window is read in part`() {
        val whole = page()
        assertEquals(Verdict.Allow, atExecution(confirm, autonomous(whole), again(whole, "s2")))
        val read = again(page(partial = setOf(1)), "s9")
        assertInstanceOf(Verdict.Confirm::class.java, atExecution(confirm, autonomous(whole), read))
    }

    @Test
    fun `once approved where its window was read in part, it is made while that stays so`() {
        val partly = page(partial = setOf(1))
        val approved = approvedIn(confirm, partly, again(partly, "s2"))
        assertEquals(Verdict.Allow, judge(confirm, approved))
        assertEquals(Verdict.Allow, atExecution(confirm, approved, again(partly, "s3")))
    }

    @Test
    fun `once approved, it is asked again when what was read of its dialog sends no more, or only now`() {
        val pairs =
            listOf(
                page("发送给张三？", partial = setOf(1)) to page("共 3 项", partial = setOf(1)),
                page("删除全部记录？", "发送给张三？", partial = setOf(1)) to page("删除全部记录？", "共 3 项", partial = setOf(1)),
            )
        for ((one, other) in pairs + pairs.map { (one, other) -> other to one }) {
            // The two cards are equal: a send read and one that may be missing are both one that cannot be checked.
            assertEquals(asked(confirm, one), asked(confirm, other))
            assertInstanceOf(Verdict.Confirm::class.java, judge(confirm, approvedIn(confirm, one, again(other, "s2"))))
            val held = approvedIn(confirm, one, again(one, "s2"))
            assertEquals(Verdict.Allow, judge(confirm, held))
            assertInstanceOf(Verdict.Confirm::class.java, atExecution(confirm, held, again(other, "s3")))
        }
    }
}
