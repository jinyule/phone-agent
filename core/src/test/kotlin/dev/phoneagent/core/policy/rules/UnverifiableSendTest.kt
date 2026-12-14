package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.chat
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.policy.rules.Sends.policy
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * A send on a screen it cannot be bound on (policy-rules.md §6.5) asks the user at every level,
 * with a card that says what it sends or to whom cannot be checked; approved, it runs while both
 * screens stay so (S' and the port's read compared by the card alone).
 */
class UnverifiableSendTest {
    private val send = tap("e1")

    /** A chat drawn where the tree does not reach: read sparsely, no draft field, a send button. */
    private fun canvas(id: String = "s1"): ScreenSnapshot {
        val page = chat("明天见", id).copy(quality = TreeQuality.SPARSE)
        return page.copy(elements = page.elements.filterNot { it.ref == ElementRef("e2") })
    }

    private fun card(verdict: Verdict): ConfirmCard = assertInstanceOf(Verdict.Confirm::class.java, verdict).card

    /** [page] with the element [ref] named [name]. */
    private fun renamed(
        page: ScreenSnapshot,
        ref: String,
        name: String,
    ): ScreenSnapshot =
        page.copy(
            elements =
                page.elements.map {
                    if (it.ref ==
                        ElementRef(ref)
                    ) {
                        it.copy(name = name)
                    } else {
                        it
                    }
                },
        )

    private fun ScreenSnapshot.button(): UiElement = elements.single { it.ref == ElementRef("e1") }

    @Test
    fun `a send that cannot be bound asks at every level, already confirmed for the app or not`() {
        val asked =
            SecurityLevel.entries.flatMap { level ->
                listOf(
                    judge(send, ctx(level, canvas(), operated = setOf(APP))),
                    judge(send, ctx(level, canvas(), operated = setOf(APP), outwardConfirmed = setOf(APP))),
                    judge(send, ctx(level, canvas(), operated = setOf(APP), unattended = true)),
                )
            }
        val cards = asked.map(::card)
        assertEquals(List(9) { true }, cards.map { it.unverifiable })
        assertEquals(List(9) { ConfirmReason.OUTWARD }, cards.map { it.reason })
        assertEquals(Verdict.Allow, judge(send, ctx(SecurityLevel.AUTONOMOUS, chat("明天见"), operated = setOf(APP))))
        val bound = judge(send, ctx(SecurityLevel.STANDARD, chat("明天见"), operated = setOf(APP)))
        assertEquals(false, card(bound).unverifiable)
    }

    @Test
    fun `it asks for the confirmation its kind asks for, else for an outward one`() {
        val autonomous = ctx(SecurityLevel.AUTONOMOUS, renamed(canvas(), "e1", "发送并删除原图"), operated = setOf(APP))
        assertEquals(ConfirmReason.DELETE, card(judge(send, autonomous)).reason)
        // A send the resolver took for a move only, say by a declared risk.
        val moving = ActionIntent(IntentKind.NAVIGATE, APP, canvas().button())
        val ctx = ctx(SecurityLevel.AUTONOMOUS, canvas(), operated = setOf(APP))
        val asked = card(policy.engine.evaluate(send, moving, ctx))
        assertEquals(ConfirmReason.OUTWARD to true, asked.reason to asked.unverifiable)
        // Approved, the re-check asks for the same: S' still cannot be bound, the card is the same.
        val approved = ctx.copy(screen = canvas("s2"), approved = asked, approvedOn = JudgedRead(canvas(), moving))
        assertEquals(Verdict.Allow, policy.engine.evaluate(send, moving.copy(target = canvas("s2").button()), approved))
    }

    @Test
    fun `approved, it runs while both screens cannot be bound and the card is the same`() {
        val approved = approvedIn(send, canvas(), canvas("s2"), SecurityLevel.AUTONOMOUS)
        assertEquals(Verdict.Allow, judge(send, approved))
        assertEquals(Verdict.Allow, atExecution(send, approved, again(canvas(), "s3")))
        val bound = again(chat("明天见"), "s3").copy(quality = TreeQuality.SPARSE)
        assertEquals(false, card(atExecution(send, approved, bound)).unverifiable)
        val other = renamed(canvas("s3"), "t1", "李四")
        assertEquals("李四", card(atExecution(send, approved, other)).target)
    }

    @Test
    fun `a screen without a draft field that is read well binds the page`() {
        val page = canvas().copy(quality = TreeQuality.GOOD)
        assertEquals(Verdict.Allow, judge(send, ctx(SecurityLevel.AUTONOMOUS, page, operated = setOf(APP))))
        val plain = el("e1", "查看详情", bounds = box(820, 900, 999, 960))
        val navigate = canvas().copy(elements = listOf(canvas().elements.first(), plain))
        assertEquals(Verdict.Allow, judge(send, ctx(SecurityLevel.AUTONOMOUS, navigate, operated = setOf(APP))))
    }
}
