package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.JudgedRead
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
import dev.phoneagent.core.policy.rules.Sends.policy
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.RiskClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * The card asked again for a call by ref whose element the fresh screen numbered anew, of a tool
 * that declares a risk class (policy-rules.md §2, §6.3): the call resolves on the fresh screen at
 * least as that class, and so does the card built for the element it is paired with there, which
 * then keeps the amount, the recipient and the draft, or the label, that class shows.
 */
class RenumberedFloorTest {
    private val next = tap("e1")

    /** The card [risk]'s tap on e1 asks again on [fresh], once the one it asked on [planned] was approved. */
    private fun again(
        risk: RiskClass,
        planned: ScreenSnapshot,
        fresh: ScreenSnapshot,
    ): ConfirmCard {
        val asked = policy.resolver.resolve(next, risk, planned)
        val first = policy.engine.evaluate(next, asked, ctx(SecurityLevel.STANDARD, planned, operated = setOf(APP)))
        val approved = assertInstanceOf(Verdict.Confirm::class.java, first).card
        val context =
            ctx(SecurityLevel.STANDARD, fresh, operated = setOf(APP))
                .copy(approved = approved, approvedOn = JudgedRead(planned, asked))
        val verdict = policy.engine.evaluate(next, policy.resolver.resolve(next, risk, fresh), context)
        return assertInstanceOf(Verdict.Confirm::class.java, verdict).card
    }

    @Test
    fun `a tool that spends keeps the amount next to the control on the card asked again`() {
        val checkout = { ref: String, price: String, id: String ->
            screen(
                text("t1", "实付 $price", box(0, 900, 400, 960), window = 1),
                el(ref, "下一步", bounds = box(600, 900, 999, 960)).copy(window = 1),
                id = id,
            )
        }
        val card = again(RiskClass.SPEND, checkout("e1", "¥20", "s1"), checkout("e9", "¥99", "s2"))
        assertEquals(
            Triple(ConfirmReason.SPEND, "下一步", Money(9900, null)),
            Triple(card.reason, card.target, card.amount),
        )
    }

    /** A chat with 张三 holding [draft], with [label] on the control [ref]. */
    private fun chat(
        ref: String,
        label: String,
        draft: String,
        id: String,
    ): ScreenSnapshot =
        screen(
            text("t1", "张三", box(0, 40, 500, 100), window = 1),
            field("f1", focused = true).copy(value = draft, window = 1),
            el(ref, label, bounds = box(600, 900, 999, 960)).copy(window = 1),
            id = id,
        )

    @Test
    fun `a tool that reaches out keeps the recipient and the draft on the card asked again`() {
        val card = again(RiskClass.OUTWARD, chat("e1", "下一步", "明天见", "s1"), chat("e9", "下一步", "改过的草稿", "s2"))
        assertEquals("张三" to "改过的草稿", card.target to card.content)
    }

    @Test
    fun `a tool that changes settings keeps the label of the control that also sends on the card asked again`() {
        val card = again(RiskClass.SETUP, chat("e1", "发送", "明天见", "s1"), chat("e9", "发送", "明天见", "s2"))
        assertEquals(ConfirmReason.SETTINGS to "张三（发送）", card.reason to card.target)
    }
}
