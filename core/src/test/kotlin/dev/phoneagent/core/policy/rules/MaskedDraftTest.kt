package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.FieldClass
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.intentOf
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * Typing into a field the system masks is the user's, whatever its label says it holds
 * (policy-rules.md §5): a masked 银行卡号 is handed over as a password is, with a submit or
 * without, planned, on the re-check and at execution. The same field not masked is typed into by
 * the agent, its text masked on the card.
 */
class MaskedDraftTest {
    private val number = "6222021200091234"

    /** Typing [number] into e2 by ref, or without one ([ref] `null`: into the focused field). */
    private fun typing(
        ref: String? = "e2",
        submit: Boolean = true,
    ): ToolCall = call("phone_type", "screen" to "s1", "ref" to ref, "text" to number, "submit" to submit)

    /** A page binding a bank card: the card number field e2, [masked] or not, and 提交. */
    private fun page(
        masked: Boolean,
        id: String = "s1",
        hint: String = "银行卡号",
        flags: Set<ScreenFlag> = emptySet(),
    ): ScreenSnapshot =
        screen(
            text("t1", "绑定银行卡", box(0, 40, 500, 100)),
            field("e2", hint = hint, secret = masked, focused = true).copy(name = "请填写"),
            el("e1", "提交", bounds = box(820, 900, 999, 960)),
            id = id,
            flags = flags,
        )

    private fun assertHandedOver(
        verdict: Verdict,
        said: String,
        kind: HandoffKind = HandoffKind.PASSWORD,
    ) = assertEquals(kind, assertInstanceOf(Verdict.HandOff::class.java, verdict, said).kind, said)

    @Test
    fun `a container ref hands off even a nested masked field after a plain one`() {
        val group = el("e1", "填写")
        val plain = field("e2").copy(parent = group.ref)
        val inner = el("e3").copy(parent = group.ref)
        val masked = field("e4", hint = "银行卡号", secret = true).copy(parent = inner.ref)
        val type = typing("e1", submit = false)
        val mixed = screen(group, plain, inner, masked)
        assertEquals(Verdict.Allow, judge(type, ctx(screen = screen(group, plain))))
        assertEquals(Verdict.Allow, judge(type, ctx(screen = screen(group, masked.copy(parent = null)))))
        assertHandedOver(judge(type, ctx(screen = screen(group.copy(name = "密码"), plain))), "named container")
        assertEquals(Verdict.Allow, judge(typing("e2", submit = false), ctx(screen = mixed)))
        assertHandedOver(judge(type, ctx(screen = mixed)), "nested after plain")
    }

    @Test
    fun `a container ref hands off its masked child even on submit`() {
        val group = el("e1", "填写")
        val masked = field("e2", secret = true).copy(parent = group.ref)
        assertHandedOver(judge(typing("e1"), ctx(screen = screen(group, masked))), "only child")
    }

    @Test
    fun `typing into a masked field is handed over whatever it is labelled, at every level`() {
        for (hint in listOf("银行卡号", "身份证号码", "Card number", "收款人姓名")) {
            val masked = page(masked = true, hint = hint)
            for (typing in listOf(typing(), typing(submit = false), typing(ref = null), typing(null, submit = false))) {
                val intent = intentOf(typing, masked)
                assertEquals(IntentKind.INPUT to FieldClass.PASSWORD, intent.kind to intent.fieldClass, hint)
                for (level in SecurityLevel.entries) {
                    assertHandedOver(judge(typing, ctx(level, masked, operated = setOf(APP))), "$hint $level")
                }
            }
        }
    }

    @Test
    fun `it is handed over on a payment page, before paying or refusing to pay unattended`() {
        val pays = page(masked = true, flags = setOf(ScreenFlag.PAYMENT))
        assertHandedOver(judge(typing(), ctx(screen = pays)), "attended")
        assertHandedOver(judge(typing(), ctx(screen = pays, unattended = true)), "unattended")
    }

    @Test
    fun `it is handed over on a re-check and at execution once the field is masked`() {
        val plain = page(masked = false)
        val masked = page(masked = true, id = "s9")
        assertHandedOver(judge(typing(), approvedIn(typing(), plain, masked)), "re-check")
        assertHandedOver(atExecution(typing(), autonomous(plain), masked), "execution")
        val approved = approvedIn(typing(), plain, again(plain, "s2"))
        assertHandedOver(atExecution(typing(), approved, masked), "execution once approved")
    }

    @Test
    fun `a card number field not masked is typed into by the agent, masked on the card`() {
        val plain = page(masked = false)
        assertEquals(FieldClass.BANK_CARD, intentOf(typing(submit = false), plain).fieldClass)
        assertEquals(IntentKind.OUTWARD, intentOf(typing(), plain).kind)
        val card = asked(typing(), plain)
        assertEquals(ConfirmReason.OUTWARD to false, card.reason to card.unverifiable)
        assertEquals("************1234", card.content)
        assertEquals(Verdict.Allow, judge(typing(), autonomous(plain)))
        for (level in SecurityLevel.entries) {
            val edits = judge(typing(submit = false), ctx(level, plain, operated = setOf(APP)))
            assertEquals(Verdict.Allow, edits, "$level")
        }
        val unchanged = judge(typing(), approvedIn(typing(), plain, page(masked = false, id = "s9")))
        assertEquals(Verdict.Allow, unchanged)
    }
}
