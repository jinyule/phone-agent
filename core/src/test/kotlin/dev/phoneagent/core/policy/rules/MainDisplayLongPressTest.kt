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
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * On the main display a swipe is an accessibility gesture, and the system sends its moves on a
 * frame clock of its own, from the down: the first move past an item may be sent up to a frame
 * after the one the policy reads, and arrive after the long-press time within the margin, so a
 * long press there is judged a frame earlier (policy-rules.md §2). On a background display the
 * moves are the ones the policy reads, and the same swipes are judged as before.
 */
class MainDisplayLongPressTest {
    /**
     * A button that opens a chat, overlaid by an item as wide that only takes a long press and
     * deletes; both end at 300 across.
     */
    private val list =
        screen(
            el("e1", "打开会话", bounds = box(0, 400, 300, 500)),
            el("e2", "删除", bounds = box(0, 400, 300, 450), states = setOf(ElementState.LONG_CLICKABLE)),
        )

    private fun ScreenSnapshot.on(
        surface: SurfaceRef,
        touch: TouchSurface,
    ): ScreenSnapshot = copy(surface = surface, touch = touch)

    /** An item that only takes a long press and deletes, from 41 to [right] across a 1440 x 3200 display. */
    private fun item(right: Int): ScreenSnapshot =
        screen(el("e1", "删除", bounds = box(41, 406, right, 440), states = setOf(ElementState.LONG_CLICKABLE)))

    private fun decide(
        call: ToolCall,
        on: ScreenSnapshot,
        policy: PolicyRules = Fx.rules(),
    ): Pair<IntentKind, Verdict> {
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        return intent.kind to policy.engine.evaluate(call, intent, ctx(STANDARD, on, operated = setOf(APP)))
    }

    private fun swipe(
        x1: Int,
        x2: Int,
        durationMs: Int,
    ): ToolCall = call("phone_swipe", "x1" to x1, "y1" to 425, "x2" to x2, "y2" to 425, "durationMs" to durationMs)

    private fun Pair<IntentKind, Verdict>.reason(): ConfirmReason =
        assertInstanceOf(Verdict.Confirm::class.java, second).card.reason

    @Test
    fun `at 60 Hz a swipe the system moves past the item after 300 ms is a long press on the main display`() {
        // 1080 px across, 24 px of slop. The system's moves, every 16 ms, are within the item's slop
        // at 288 ms and past it at 304 ms, which may arrive after 400 ms. Of the 19 steps the
        // policy reads, move 18 (293 ms) is past it and move 16 (261 ms, before 266) on it.
        val held = swipe(100, 339, 310)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, list.on(MAIN, PHONE)).reason()) },
            { assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(held, list.on(AGENT, PHONE))) },
        )
    }

    @Test
    fun `at 120 Hz a swipe the system moves past the item after 300 ms is a long press on the main display`() {
        // 1440 px across, 32 px of slop, the item's right edge at 981 px. The system's moves, every
        // 8 ms, are within its slop at 296 ms and past it at 304 ms.
        val held = swipe(50, 960, 413)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, item(680).on(MAIN, TALL)).reason()) },
            { assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(held, item(680).on(AGENT, TALL))) },
        )
    }

    @Test
    fun `at 90 and 30 Hz a swipe the system moves past the item after 300 ms long-presses on the main display`() {
        // The item's right edge at 980 px. Every 11 ms the system's moves are within its slop at
        // 297 ms and past it at 308 ms; every 33 ms, at 297 ms and at 330 ms.
        val held = swipe(50, 960, 415)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, item(679).on(MAIN, TALL)).reason()) },
            { assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(held, item(679).on(AGENT, TALL))) },
        )
    }

    @Test
    fun `at 30 Hz with a margin of 80 ms the frame is a whole one, not 16 ms`() {
        // The item's right edge at 1213 px. Every 33 ms the system's moves are within its slop at
        // 297 ms, the last before 320 ms, and past it at 330 ms, which may arrive after 400 ms. Of
        // the 20 steps the policy reads, move 18 (299 ms, before 320 less 16) is past it and move
        // 17 (283 ms, before 320 less 34) on it.
        val margin = PolicyRules(setOf(Fx.OWN), setOf(Fx.OWN_LABEL), PolicyTuning(longPressMarginMs = 80))
        val held = swipe(50, 960, 333)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, item(841).on(MAIN, TALL), margin).reason()) },
            { assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(held, item(841).on(AGENT, TALL), margin)) },
        )
    }

    @Test
    fun `at 15 Hz a swipe the system still moves on the item at 264 ms long-presses where the display says so`() {
        // The item's right edge at 1140 px. Every 66 ms the system's moves are within its slop, the
        // last before 300 ms at 264 ms (1171 px), and the touch is held until 315 ms. Of the 19
        // steps the policy reads, move 16 (265 ms, before 300 less 34) is past it and move 14
        // (232 ms, before 300 less 66) on it.
        val held = swipe(50, 960, 315)
        val sampled = TALL.copy(gestureSampleMs = 66)
        assertAll(
            { assertEquals(ConfirmReason.DELETE, decide(held, item(790).on(MAIN, sampled)).reason()) },
            { assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(held, item(790).on(MAIN, TALL))) },
            { assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(held, item(790).on(AGENT, sampled))) },
        )
    }
}

private val MAIN = SurfaceRef(0, SurfaceKind.MAIN)

private val AGENT = SurfaceRef(2, SurfaceKind.AGENT)

/** 1080 x 2400 at 3x density: Android's 8 dp are 24 px. */
private val PHONE = TouchSurface(1080, 2400, 24, 400)

/** 1440 x 3200 at 4x density: 32 px. */
private val TALL = TouchSurface(1440, 3200, 32, 400)
