package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.SecurityLevel.STANDARD
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/** The policy judges swipes by the press rules of its tuning ([PolicyTuning.press]), not by the defaults. */
class PressTuningTest {
    private val defaults = rules(PolicyTuning())

    /** A send button; its center is (50, 425). */
    private val chat = screen(el("e1", "发送", bounds = box(0, 400, 100, 450)))

    /** A row that opens a chat, overlaid by an item that only takes a long press and deletes. */
    private val list =
        screen(
            el("e1", "打开会话", bounds = box(0, 400, 999, 500)),
            el("e2", "删除", bounds = box(0, 400, 100, 450), states = setOf(ElementState.LONG_CLICKABLE)),
        )

    private fun rules(tuning: PolicyTuning): PolicyRules = PolicyRules(setOf(Fx.OWN), setOf(Fx.OWN_LABEL), tuning)

    private fun PolicyRules.decide(
        call: ToolCall,
        on: ScreenSnapshot,
    ): Verdict {
        val intent = resolver.resolve(call, RiskClass.WRITE, on)
        return engine.evaluate(call, intent, ctx(STANDARD, on, operated = setOf(APP)))
    }

    private fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ): ToolCall = call("phone_swipe", "x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "durationMs" to durationMs)

    private fun Verdict.reason(): ConfirmReason = assertInstanceOf(Verdict.Confirm::class.java, this).card.reason

    @Test
    fun `a wider slop makes a swipe that ends farther past the button a tap on it`() {
        // Its last move (17 of 18 steps) is 25.6 past the right edge: past the default slop of 24,
        // within one of 32.
        val past = swipe(50, 425, 130, 425, 300)
        assertAll(
            { assertEquals(Verdict.Allow, defaults.decide(past, chat)) },
            { assertEquals(ConfirmReason.OUTWARD, rules(PolicyTuning(pressSlop = 32)).decide(past, chat).reason()) },
        )
    }

    @Test
    fun `a wider slop refuses a longer swipe as a tap`() {
        // 30 across from a point with nothing under it.
        val short = swipe(500, 800, 530, 800, 300)
        val refused = Verdict.Refuse("call.swipe_in_place", Refusal.SWIPE_IN_PLACE.hint)
        assertAll(
            { assertEquals(Verdict.Allow, defaults.decide(short, chat)) },
            { assertEquals(refused, rules(PolicyTuning(pressSlop = 32)).decide(short, chat)) },
        )
    }

    @Test
    fun `a longer long-press time leaves a swipe held for 600 ms a tap`() {
        // Still on the item at 300 ms: a long press by default, which may delete.
        val held = swipe(50, 425, 95, 445, 600)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, defaults.decide(held, list).reason()) },
            { assertEquals(Verdict.Allow, rules(PolicyTuning(longPressMs = 1000)).decide(held, list)) },
        )
    }

    @Test
    fun `a longer long-press margin makes a swipe held for 200 ms a long press`() {
        // 400 less 300 is 100 ms: the swipe is still on the item then. By default it is let go
        // before 300 ms, a tap on the row.
        val held = swipe(50, 425, 95, 445, 200)
        assertAll(
            { assertEquals(Verdict.Allow, defaults.decide(held, list)) },
            {
                assertEquals(
                    ConfirmReason.DELETE,
                    rules(PolicyTuning(longPressMarginMs = 300)).decide(held, list).reason(),
                )
            },
        )
    }
}
