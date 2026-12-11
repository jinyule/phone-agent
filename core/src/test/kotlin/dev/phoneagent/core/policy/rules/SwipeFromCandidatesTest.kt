package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel.STANDARD
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * What a swipe does as a swipe (policy-rules.md §2) is judged on every element its down may go
 * to, not only on the one a tap there would activate: a smaller, ordinary control beside a list
 * row or a slider does not hide the row's delete or the slider's setting.
 */
class SwipeFromCandidatesTest {
    /**
     * 1080 px across: cell 301 is aimed at 325.62 px, which lies in pixel 325 (cell 300) and rounds
     * to 326 (cell 301).
     */
    private val main = TouchSurface(1080, 2400, 24, 400)

    /** 720 px across: cell 49 is aimed at 35.64 px, which lies in pixel 35 (cell 48) and rounds to 36 (cell 50). */
    private val narrow = TouchSurface(720, 1600, 16, 400)

    private fun ScreenSnapshot.on(
        kind: SurfaceKind,
        touch: TouchSurface,
    ): ScreenSnapshot = copy(surface = SurfaceRef(if (kind == SurfaceKind.MAIN) 0 else 2, kind), touch = touch)

    private fun swipe(
        from: Int,
        to: Int,
        toY: Int = 425,
    ): ToolCall = call("phone_swipe", "x1" to from, "y1" to 425, "x2" to to, "y2" to toY, "durationMs" to 300)

    /** The intent's kind and target, and the reason of the card at 标准. */
    private fun decide(
        call: ToolCall,
        on: ScreenSnapshot,
    ): Triple<IntentKind, String?, ConfirmReason?> {
        val policy = Fx.rules()
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        val verdict = policy.engine.evaluate(call, intent, ctx(STANDARD, on, operated = setOf(APP)))
        return Triple(intent.kind, intent.target?.ref?.value, (verdict as? Verdict.Confirm)?.card?.reason)
    }

    @Test
    fun `a sideways swipe from a list row deletes it although a smaller ordinary button beside it may take the down`() {
        val row = el("e1", "Inbox", bounds = box(301, 400, 999, 450))
        val other = el("e2", "Open", bounds = box(290, 400, 300, 450))
        val s = screen(row, other).on(SurfaceKind.MAIN, main)
        assertEquals(
            listOf(
                Triple(IntentKind.DELETE, "e1", ConfirmReason.DELETE),
                Triple(IntentKind.DELETE, "e1", ConfirmReason.DELETE),
                Triple(IntentKind.NAVIGATE, "e2", null),
                Triple(IntentKind.NAVIGATE, "e2", null),
            ),
            listOf(
                decide(swipe(301, 700), s),
                decide(swipe(301, 700), s.copy(elements = listOf(row))),
                decide(swipe(300, 700), s.copy(elements = listOf(other))),
                // Down the screen it deletes nothing: on what a tap there activates, the smaller of two equals.
                decide(swipe(301, 301, toY = 900), s),
            ),
        )
    }

    @Test
    fun `the row deletes when the down really is on it and the button ends a cell before`() {
        // The helper rounds 35.64 px to 36: the row's first pixel, normalized to cell 50.
        val row = el("e1", "张三 你好", bounds = box(50, 400, 999, 450))
        val avatar = el("e2", "头像", bounds = box(40, 400, 49, 450))
        val s = screen(row, avatar).on(SurfaceKind.AGENT, narrow)
        assertEquals(Triple(IntentKind.DELETE, "e1", ConfirmReason.DELETE), decide(swipe(49, 400), s))
    }

    @Test
    fun `in the settings app a swipe from a slider sets it though a smaller button beside it may take the down`() {
        val slider = el("e1", bounds = box(301, 400, 999, 450), role = ElementRole.PROGRESS, states = emptySet())
        val other = el("e2", "Open", bounds = box(290, 400, 300, 450))
        val s = screen(slider, other, pkg = Pages.SETTINGS).on(SurfaceKind.MAIN, main)
        assertEquals(
            listOf(
                Triple(IntentKind.SETTINGS, "e1", ConfirmReason.SETTINGS),
                Triple(IntentKind.SETTINGS, "e1", ConfirmReason.SETTINGS),
            ),
            listOf(
                decide(swipe(301, 700), s),
                decide(swipe(301, 700), s.copy(elements = listOf(slider))),
            ),
        )
    }

    /**
     * In the settings app a row that deletes and a toggle that sets may both take the down: the
     * swipe deletes the row, and its card says so. A tap there is on the toggle, so the toggle is
     * always gone through first; in the first pair it comes again after the row. A more severe
     * candidate replaces an earlier, less severe one; a later, less severe one does not replace it.
     */
    @Test
    fun `a swipe that may delete a row or set a toggle deletes the row, also when the toggle comes after it`() {
        // The toggle first, as what a tap there is on; then the thin row, smaller; then the toggle again.
        val thinRow = el("e1", "Inbox", bounds = box(301, 420, 999, 430))
        val wideToggle = el("e2", bounds = box(290, 300, 999, 600), role = ElementRole.SWITCH)
        // The small toggle first, and again as the smaller candidate; then the row, which also takes cell 300.
        val smallToggle = el("e2", bounds = box(301, 410, 400, 440), role = ElementRole.SWITCH)
        val wideRow = el("e1", "Inbox", bounds = box(290, 300, 999, 600))
        val first = screen(thinRow, wideToggle, pkg = Pages.SETTINGS).on(SurfaceKind.MAIN, main)
        val after = screen(wideRow, smallToggle, pkg = Pages.SETTINGS).on(SurfaceKind.MAIN, main)
        assertEquals(
            List(2) { Triple(IntentKind.DELETE, "e1", ConfirmReason.DELETE) },
            listOf(decide(swipe(301, 700), first), decide(swipe(301, 700), after)),
        )
    }

    @Test
    fun `when what a tap there activates is itself a row it stays the swipe's target, before a smaller row`() {
        // Two unrelated rows at the down; the larger one deletes when tapped, so a tap there is on it.
        // Leftwards the swipe leaves both rows and presses neither: the order among them decides.
        // Rightwards it stays on the larger one, and a press there decides.
        val risky = el("e1", "删除记录", bounds = box(301, 400, 999, 450))
        val plain = el("e2", "Inbox", bounds = box(301, 400, 990, 450))
        val s = screen(risky, plain).on(SurfaceKind.MAIN, main)
        assertEquals(
            List(2) { Triple(IntentKind.DELETE, "e1", ConfirmReason.DELETE) },
            listOf(decide(swipe(400, 100), s), decide(swipe(400, 800), s)),
        )
    }
}
