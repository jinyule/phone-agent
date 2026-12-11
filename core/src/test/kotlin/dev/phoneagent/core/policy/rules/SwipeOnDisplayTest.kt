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
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * On a screen that says how its display takes touches ([ScreenSnapshot.touch]), swipes are judged
 * by that display's touch slop and long-press time (policy-rules.md §2). Swipes of 300 ms take 18
 * steps: the last move is 17/18 of the way.
 */
class SwipeOnDisplayTest {
    private val policy = Fx.rules()

    /** A send button; its center is (50, 425). */
    private val chat = screen(el("e1", "发送", bounds = box(0, 400, 100, 450)))

    /**
     * A button that opens a chat, overlaid by an item as wide that only takes a long press and
     * deletes: a tap there opens the chat. Both end at 300 across, short of a list row.
     */
    private val list =
        screen(
            el("e1", "打开会话", bounds = box(0, 400, 300, 500)),
            el("e2", "删除", bounds = box(0, 400, 300, 450), states = setOf(ElementState.LONG_CLICKABLE)),
        )

    private fun ScreenSnapshot.on(touch: TouchSurface): ScreenSnapshot = copy(touch = touch)

    private fun decide(
        call: ToolCall,
        on: ScreenSnapshot,
    ): Verdict {
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        return policy.engine.evaluate(call, intent, ctx(STANDARD, on, operated = setOf(APP)))
    }

    private fun kind(
        call: ToolCall,
        on: ScreenSnapshot,
    ): IntentKind = policy.resolver.resolve(call, RiskClass.WRITE, on).kind

    private fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int = 300,
    ): ToolCall = call("phone_swipe", "x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "durationMs" to durationMs)

    private fun tap(
        x: Int,
        y: Int,
    ): ToolCall = call("phone_tap", "screen" to "s1", "x" to x, "y" to y)

    private fun Verdict.reason(): ConfirmReason = assertInstanceOf(Verdict.Confirm::class.java, this).card.reason

    @Test
    fun `at 4x density a swipe whose last move is within the display's touch slop of the button is a tap on it`() {
        // 32 px are 33 cells across 1080. From the edge to 126 moves 26: within them, a tap, refused
        // as one; by default its last move, at 124.6, is past the button's slop of 24. To 136 it
        // moves 86, and its last move, at 131.2, is within 33 of the edge.
        val fromTheEdge = swipe(100, 425, 126, 425)
        val past = swipe(50, 425, 136, 425)
        val refused = Verdict.Refuse("call.swipe_in_place", Refusal.SWIPE_IN_PLACE.hint)
        assertAll(
            { assertEquals(refused, decide(fromTheEdge, chat.on(DENSE))) },
            { assertEquals(IntentKind.NAVIGATE, kind(fromTheEdge, chat)) },
            { assertEquals(Verdict.Allow, decide(fromTheEdge, chat)) },
            { assertEquals(ConfirmReason.OUTWARD, decide(past, chat.on(DENSE)).reason()) },
            { assertEquals(Verdict.Allow, decide(past, chat)) },
        )
    }

    @Test
    fun `on a 320 dp wide screen the slop is wider than the least, and a swipe just past it is a swipe`() {
        // 27 px are 28 cells across 1080: the last move to 132 is at 127.4, to 133 at 128.4.
        assertAll(
            { assertEquals(ConfirmReason.OUTWARD, decide(swipe(50, 425, 125, 425), chat.on(NARROW)).reason()) },
            { assertEquals(ConfirmReason.OUTWARD, decide(swipe(50, 425, 132, 425), chat.on(NARROW)).reason()) },
            { assertEquals(Verdict.Allow, decide(swipe(50, 425, 132, 425), chat)) },
            { assertEquals(IntentKind.NAVIGATE, kind(swipe(50, 425, 133, 425), chat.on(NARROW))) },
            { assertEquals(Verdict.Allow, decide(swipe(50, 425, 133, 425), chat.on(NARROW))) },
        )
    }

    @Test
    fun `at 3x density the slop across is 26 cells, so the swipe in place it refuses is wider`() {
        val refused = Verdict.Refuse("call.swipe_in_place", Refusal.SWIPE_IN_PLACE.hint)
        assertAll(
            { assertEquals(refused, decide(swipe(500, 800, 526, 800), chat.on(PHONE))) },
            { assertEquals(Verdict.Allow, decide(swipe(500, 800, 527, 800), chat.on(PHONE))) },
            { assertEquals(Verdict.Allow, decide(swipe(500, 800, 526, 800), chat)) },
            // Down, 26 px of 2400 are 12 cells: the least, 24, counts.
            { assertEquals(refused, decide(swipe(500, 800, 500, 824), chat.on(PHONE))) },
            { assertEquals(Verdict.Allow, decide(swipe(500, 800, 500, 825), chat.on(PHONE))) },
        )
    }

    @Test
    fun `a swipe past the item's edge at the long-press time is a long press when its moves until then were on it`() {
        // 25 steps: move 18 is sent at 293 ms at x = 265.6, on the item. A line drawn at the swipe's
        // pace is at 325.5 at 400 ms, past the item and its slop of 24 or 26.
        val held = swipe(100, 425, 330, 425, 408)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, list.on(PHONE)).reason()) },
            { assertEquals(ConfirmReason.DELETE, decide(held, list).reason()) },
            { assertEquals(Verdict.Allow, decide(tap(100, 425), list)) },
        )
    }

    @Test
    fun `the display's long-press time counts when it is shorter`() {
        // Long-pressing at 250 ms, less 100: a swipe of 200 ms still on the item may be a long press.
        val quick = TouchSurface(1080, 2400, 24, 250)
        val held = swipe(50, 425, 95, 445, 200)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, list.on(quick)).reason()) },
            { assertEquals(Verdict.Allow, decide(held, list.on(PHONE))) },
        )
    }

    private companion object {
        /** 1080 x 2400 at 3x density: Android's 8 dp are 24 px. */
        val PHONE = TouchSurface(1080, 2400, 24, 400)

        /** 1080 x 2400 at 4x density: 32 px. */
        val DENSE = TouchSurface(1080, 2400, 32, 400)

        /** 1080 x 2400 at 3.375x density, 320 dp across: 27 px. */
        val NARROW = TouchSurface(1080, 2400, 27, 400)
    }
}
