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

    private val settings = Reading(PolicyTuning()).settings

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

    private fun dialog(
        vararg extra: UiElement,
        title: String = "要删除应用数据吗？",
        body: String = "此应用的所有数据都将被永久删除。",
        drawn: String? = "删除",
        activity: String = "com.android.settings.SubSettings",
    ): ScreenSnapshot =
        screen(
            text("t3", title, box(100, 400, 900, 450)).copy(window = 2),
            text("t4", body, box(100, 460, 900, 520)).copy(window = 2),
            el("e8", "取消", bounds = box(100, 600, 449, 660)).copy(window = 2),
            *extra,
            pkg = Pages.SETTINGS,
            ocr = drawn?.let { listOf(ocr(it, box(450, 600, 900, 660))) },
        ).copy(
            activity = activity,
            surface = SurfaceRef(0, SurfaceKind.MAIN),
            touch = narrow,
        )

    /** [dialog] about deleting a record rather than an app's data. */
    private fun record(
        vararg extra: UiElement,
        activity: String = "com.android.settings.SubSettings",
    ): ScreenSnapshot = dialog(*extra, title = "要删除这条记录吗？", body = "此记录将被永久删除。", activity = activity)

    /** A tap on the edge of the dialog's "取消", beside the drawn "删除". */
    private val beside = call("phone_tap", "screen" to "s1", "x" to 449, "y" to 630)

    /**
     * A deleting button only drawn in a dialog that manages an app, beside a control that may take
     * the touch: the intent names no control, and every control beside it is checked against its
     * own dialog.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn beside a control of a dialog that manages the app is still refused`(
        level: SecurityLevel,
    ) {
        val s = dialog()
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

    /**
     * Another window's smaller ordinary control under the same touch does not hide the managing
     * dialog's control when the intent names no target: every control the touch may reach is
     * checked against its own dialog.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn beside a managing dialog is still refused when another window overlaps`(
        level: SecurityLevel,
    ) {
        val overlay = el("e9", "悬浮球", bounds = box(440, 625, 449, 635)).copy(window = 3)
        val s = dialog(overlay)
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

    /**
     * Another window's larger ordinary control under the same touch, beside the drawn button and
     * not over it, does not hide the managing dialog's smaller control either: every control the
     * touch may reach is checked, not only the smallest or the largest.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn beside a managing dialog is still refused when a larger window overlaps`(
        level: SecurityLevel,
    ) {
        val overlay = el("e9", "播放器", bounds = box(250, 500, 449, 700)).copy(window = 3)
        val s = dialog(overlay)
        val verdict = decide(beside, ctx(level, s, operated = setOf(Pages.SETTINGS)))
        assertEquals(
            listOf(IntentKind.DELETE, null, "hard.app_management"),
            listOf(
                intent(beside, s).kind,
                intent(beside, s).target,
                assertInstanceOf(Verdict.Refuse::class.java, verdict).reason,
            ),
        )
    }

    /**
     * A dialog about deleting a record, not an app, on a page that is no app's settings page: the
     * drawn button asks as any deletion does.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn in a dialog that is not about managing an app is not refused`(level: SecurityLevel) {
        val s = record()
        val verdict = decide(beside, ctx(level, s, operated = setOf(Pages.SETTINGS)))
        assertEquals(
            listOf(IntentKind.DELETE, null, false, deleting(level)),
            listOf(intent(beside, s).kind, intent(beside, s).target, settings.isAppDetails(s), outcome(verdict)),
        )
    }

    /**
     * The same dialog about a record, on an app's details page: the control beside the drawn button
     * is checked against its own dialog, which manages no app, so the deletion only asks.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn in a dialog about a record on an app's details page is not refused`(
        level: SecurityLevel,
    ) {
        val s = record(activity = "com.android.settings.applications.InstalledAppDetails")
        val verdict = decide(beside, ctx(level, s, operated = setOf(Pages.SETTINGS)))
        assertEquals(
            listOf(IntentKind.DELETE, null, true, deleting(level)),
            listOf(intent(beside, s).kind, intent(beside, s).target, settings.isAppDetails(s), outcome(verdict)),
        )
    }

    /**
     * The same dialog about a record over an app's info page, whose window can stop and uninstall
     * the app: the touch reaches only the dialog's control, and only the dialog that control is in
     * is checked, not the page behind it.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a deleting button drawn in a dialog about a record over an app's info page is not refused`(
        level: SecurityLevel,
    ) {
        val s =
            record(
                el("b1", "强行停止", bounds = box(0, 200, 499, 260)).copy(window = 1),
                el("b2", "卸载", bounds = box(500, 200, 999, 260)).copy(window = 1),
            )
        val verdict = decide(beside, ctx(level, s, operated = setOf(Pages.SETTINGS)))
        assertEquals(
            listOf(IntentKind.DELETE, null, true, deleting(level)),
            listOf(intent(beside, s).kind, intent(beside, s).target, settings.isAppDetails(s), outcome(verdict)),
        )
    }

    /**
     * When the intent names a control of its own in another window, that control's own dialog
     * decides; the managing dialog behind another candidate under the same touch is not blamed
     * for the named control's deleting risk.
     */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `a named deleting control in another window is not refused through a managing dialog beside it`(
        level: SecurityLevel,
    ) {
        val overlayDelete = el("e9", "删除", bounds = box(440, 625, 449, 635)).copy(window = 3)
        val s = dialog(overlayDelete, drawn = null)
        val tap = call("phone_tap", "screen" to "s1", "x" to 445, "y" to 630)
        val verdict = decide(tap, ctx(level, s, operated = setOf(Pages.SETTINGS)))
        assertEquals(
            listOf(IntentKind.DELETE, "e9", deleting(level)),
            listOf(intent(tap, s).kind, intent(tap, s).target?.ref?.value, outcome(verdict)),
        )
    }

    /** Reading a dialog that manages an app activates none of its controls, "确定" included. */
    @ParameterizedTest
    @EnumSource(SecurityLevel::class)
    fun `reading a dialog that manages an app is let through`(level: SecurityLevel) {
        val s = dialog(el("e7", "确定", bounds = box(450, 600, 900, 660)).copy(window = 2), drawn = null)
        val look = call("phone_observe")
        val read = policy.resolver.resolve(look, RiskClass.READ, s)
        assertEquals(
            listOf(IntentKind.READ, null, Verdict.Allow),
            listOf(
                read.kind,
                read.target,
                policy.engine.evaluate(look, read, ctx(level, s, operated = setOf(Pages.SETTINGS))),
            ),
        )
    }

    /** What a deletion that is not refused comes to at [level]: let through, or asked about. */
    private fun deleting(level: SecurityLevel): Any =
        if (level == SecurityLevel.AUTONOMOUS) Verdict.Allow else ConfirmReason.DELETE

    /** The verdict, or the reason on its card when it asks the user. */
    private fun outcome(verdict: Verdict): Any = if (verdict is Verdict.Confirm) verdict.card.reason else verdict
}
