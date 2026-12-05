package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.ocr
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The intent names the element its most severe risk comes from (policy-rules.md §2, §4): when that
 * risk is read from cells without any element, it names none, so a spend there is about what the
 * page pays rather than about a price on a control beside it, and approving its card does not
 * carry over to another total.
 */
class RiskSourceTest {
    private val policy = Fx.rules()

    /** 720 px across: cell 49 rounds to pixel 36, which is cell 50; the down may land in 48..50. */
    private val narrow = TouchSurface(720, 1600, 16, 400)

    /** A control beside the cell after it, with a price of its own in its label. */
    private val points = el("e1", "积分 ¥1", bounds = box(20, 400, 49, 450))

    private val pay = el("e2", "立即支付", bounds = box(50, 400, 120, 450))

    private val tileA = el("e3", "套餐A ¥12", bounds = box(0, 400, 49, 450))

    private val tileB = el("e4", "套餐B ¥15", bounds = box(51, 400, 120, 450))

    /** A payment page on the main display showing [elements], and "实付 ¥[total]" unless `null`. */
    private fun page(
        total: Int?,
        vararg elements: UiElement,
    ): ScreenSnapshot {
        val shown = elements.toList() + listOfNotNull(total?.let { text("t9", "实付 ¥$it", box(0, 900, 500, 940)) })
        return screen(*shown.toTypedArray(), flags = setOf(ScreenFlag.PAYMENT))
            .copy(surface = SurfaceRef(0, SurfaceKind.MAIN), touch = narrow)
    }

    private fun tap(x: Int): ToolCall = call("phone_tap", "screen" to "s1", "x" to x, "y" to 425, reason = "确认订单")

    private fun swipe(x: Int): ToolCall =
        call(
            "phone_swipe",
            "screen" to "s1",
            "x1" to x,
            "y1" to 425,
            "x2" to 400,
            "y2" to 425,
            "durationMs" to 300,
            reason = "确认订单",
        )

    private fun intent(
        call: ToolCall,
        on: ScreenSnapshot,
    ): ActionIntent = policy.resolver.resolve(call, RiskClass.WRITE, on)

    private fun decide(
        call: ToolCall,
        ctx: PolicyContext,
    ): Verdict = policy.engine.evaluate(call, intent(call, ctx.screen!!), ctx)

    private fun card(
        call: ToolCall,
        on: ScreenSnapshot,
    ): ConfirmCard = assertInstanceOf(Verdict.Confirm::class.java, decide(call, ctx(screen = on))).card

    /** What the intent names and what its card binds: kind, target, card reason, card target, amount. */
    private fun bound(
        call: ToolCall,
        on: ScreenSnapshot,
    ): List<Any?> {
        val card = card(call, on)
        return listOf(intent(call, on).kind, intent(call, on).target?.ref?.value, card.reason, card.target, card.amount)
    }

    private val payable = listOf(IntentKind.SPEND, null, ConfirmReason.SPEND, null, Money(3_000, null))

    @Test
    fun `a tap that pays only by a cell without any element names no control and binds the total`() {
        assertEquals(payable, bound(tap(49), page(30, points)))
    }

    @Test
    fun `approving that card does not let the tap through once the total changed`() {
        val approved = card(tap(49), page(30, points))
        val again = decide(tap(49), ctx(screen = page(40, points)).copy(approved = approved))
        val card = assertInstanceOf(Verdict.Confirm::class.java, again).card
        assertEquals(ConfirmReason.SPEND to Money(4_000, null), card.reason to card.amount)
    }

    @Test
    fun `a swipe from that cell names no control and binds the total`() {
        assertEquals(payable, bound(swipe(49), page(30, points)))
    }

    @Test
    fun `a tap on the seam between two priced tiles binds the total, not a tile's price`() {
        assertEquals(payable, bound(tap(49), page(30, tileA, tileB)))
    }

    @Test
    fun `without a total and with two prices on the page, the amount is unclear and asked again`() {
        val s = page(null, tileA, tileB)
        val first = card(tap(49), s)
        assertEquals(listOf(ConfirmReason.SPEND, null, null), listOf(first.reason, first.target, first.amount))
        val again = decide(tap(49), ctx(screen = s).copy(approved = first))
        assertEquals(first, assertInstanceOf(Verdict.Confirm::class.java, again).card)
    }

    @Test
    fun `a pay button the touch may reach is still the one named, also from the blank beside it`() {
        val named = listOf(IntentKind.SPEND, "e2", ConfirmReason.SPEND, "立即支付", Money(3_000, null))
        assertEquals(
            listOf(named, named),
            listOf(bound(tap(49), page(30, points, pay)), bound(tap(121), page(30, pay))),
        )
    }

    @Test
    fun `a tap in the middle of a priced tile is still let through`() {
        val s = page(null, tileA, tileB)
        assertEquals(
            listOf(IntentKind.NAVIGATE, "e3", Verdict.Allow),
            listOf(intent(tap(30), s).kind, intent(tap(30), s).target?.ref?.value, decide(tap(30), ctx(screen = s))),
        )
    }

    /**
     * A deleting button only drawn in a dialog that manages an app, beside a control that may take
     * the touch: the intent names no control, and the control beside it stands for its dialog.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn beside a control of a dialog that manages the app is still refused`(
        level: SecurityLevel,
    ) {
        val s =
            screen(
                text("t3", "要删除应用数据吗？", box(100, 400, 900, 450)).copy(window = 2),
                text("t4", "此应用的所有数据都将被永久删除。", box(100, 460, 900, 520)).copy(window = 2),
                el("e8", "取消", bounds = box(100, 600, 449, 660)).copy(window = 2),
                pkg = Pages.SETTINGS,
                ocr = listOf(ocr("删除", box(450, 600, 900, 660))),
            ).copy(
                activity = "com.android.settings.SubSettings",
                surface = SurfaceRef(0, SurfaceKind.MAIN),
                touch = narrow,
            )
        val tap = call("phone_tap", "screen" to "s1", "x" to 449, "y" to 630)
        val verdict = decide(tap, ctx(level, s, operated = setOf(Pages.SETTINGS)))
        assertEquals(
            listOf(IntentKind.DELETE, null, "hard.app_management"),
            listOf(
                intent(tap, s).kind,
                intent(tap, s).target,
                assertInstanceOf(Verdict.Refuse::class.java, verdict).reason,
            ),
        )
    }
}
