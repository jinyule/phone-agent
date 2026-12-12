package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.FieldClass
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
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
import dev.phoneagent.core.ports.ScreenSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

/**
 * A field the system masks whose label says what it holds is classed by its label, not as a
 * password (policy-rules.md §6.3): a masked 银行卡号 is a bank card number, and typing it with a
 * submit is a send. Its binding has no value, the masked field's text being unread, whatever is
 * typed into it: it is told by being masked, its hint and its name (§6.5). Judged on the three
 * paths: at execution without an approval (A), at execution with one (B), and on the re-check (C).
 */
class MaskedDraftTest {
    private val typing =
        call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "6222021200091234", "submit" to true)

    /** A page binding a bank card: the masked card number field e2, named [name], and 提交. */
    private fun page(
        name: String = "卡号",
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "绑定银行卡", box(0, 40, 500, 100)),
            field("e2", hint = "银行卡号", secret = true, focused = true).copy(name = name),
            el("e1", "提交", bounds = box(820, 900, 999, 960)),
            id = id,
        )

    private fun paths(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ): List<Verdict> =
        assertDoesNotThrow {
            listOf(
                atExecution(typing, autonomous(before), after),
                atExecution(typing, approvedIn(typing, before, again(before, "s2")), after),
                judge(typing, approvedIn(typing, before, after)),
            )
        }

    @Test
    fun `typing a masked card number with a submit is a send, classed by its label`() {
        val masked = page().elements[1]
        assertEquals(FieldClass.BANK_CARD, Reading(PolicyTuning()).fields.classify(masked, page()))
        assertEquals(IntentKind.OUTWARD, intentOf(typing, page()).kind)
        val card = assertDoesNotThrow { asked(typing, page()) }
        assertEquals(ConfirmReason.OUTWARD to false, card.reason to card.unverifiable)
        assertEquals(Verdict.Allow, assertDoesNotThrow { judge(typing, autonomous(page())) })
    }

    @Test
    fun `it is made on the same masked field, and not once the field is another`() {
        assertEquals(List(3) { Verdict.Allow }, paths(page(), page(id = "s9")))
        val card = asked(typing, page())
        val changed = Refusal.CHANGED_AT_EXECUTION.verdict()
        assertEquals(listOf(changed, Verdict.Confirm(card), Verdict.Confirm(card)), paths(page(), page("备用卡号", "s9")))
    }
}
