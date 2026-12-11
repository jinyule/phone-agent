package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.SecurityLevel.STANDARD
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * A swipe that stays within the touch slop (24 by default, on screens that do not say how their
 * display takes touches) is a tap and refused (policy-rules.md §6.1). One that moves farther but
 * whose last move is still on what it went down on, or within the slop of its edges, is a press
 * there on the device and judged as that tap or long press (§2). Held for the long-press time less
 * the margin (300 ms by default) with its moves until then still there, it may be a long press.
 * A swipe of 300 ms takes 18 steps: its last move is 17/18 of the way.
 */
class SwipePressTest {
    private val policy = Fx.rules()

    /** A send button; its center is (50, 425). */
    private val chat = screen(el("e1", "发送", bounds = box(0, 400, 100, 450)))

    /**
     * A wide row that opens a chat, overlaid by an item that only takes a long press and deletes
     * (not inside the row, so not part of its label): a short touch at (50, 425) opens the chat, a
     * held one may delete.
     */
    private val list =
        screen(
            el("e1", "打开会话", bounds = box(0, 400, 999, 500)),
            el("e2", "删除", bounds = box(0, 400, 100, 450), states = setOf(ElementState.LONG_CLICKABLE)),
        )

    private fun decide(
        call: ToolCall,
        level: SecurityLevel,
        on: ScreenSnapshot?,
    ): Verdict {
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        return policy.engine.evaluate(call, intent, ctx(level, on, operated = setOf(APP)))
    }

    private fun kind(
        call: ToolCall,
        on: ScreenSnapshot,
    ): IntentKind = policy.resolver.resolve(call, RiskClass.WRITE, on).kind

    private fun tap(
        x: Int,
        y: Int,
        long: Boolean = false,
    ): ToolCall = call("phone_tap", "screen" to "s1", "x" to x, "y" to y, "long" to long)

    private data class Swipe(
        val what: String,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Int,
    ) {
        val call: ToolCall
            get() = call("phone_swipe", "x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "durationMs" to durationMs)
    }

    @Test
    fun `a swipe that stays within the slop is refused as a tap, at every level, with a screen or none`() {
        val swipes =
            listOf(
                Swipe("in place", 50, 425, 50, 425, 50),
                Swipe("within the slop", 50, 425, 74, 449, 50),
                Swipe("within the slop the other way", 50, 425, 26, 401, 300),
                Swipe("held in place", 50, 425, 50, 425, 400),
                Swipe("held in place a long time", 50, 425, 50, 425, 5000),
            )
        val refused = Verdict.Refuse("call.swipe_in_place", Refusal.SWIPE_IN_PLACE.hint)
        val cells =
            SecurityLevel.entries.flatMap { level ->
                swipes.flatMap { swipe ->
                    listOf(
                        { assertEquals(refused, decide(swipe.call, level, chat), "$level ${swipe.what}") },
                        { assertEquals(refused, decide(swipe.call, level, list), "$level ${swipe.what} on the list") },
                        { assertEquals(refused, decide(swipe.call, level, null), "$level ${swipe.what}, no screen") },
                    )
                }
            }
        assertAll(cells)
    }

    @Test
    fun `a swipe just past the slop is a swipe`() {
        val past =
            listOf(
                Swipe("across, to the right", 500, 800, 525, 800, 300),
                Swipe("across, to the left", 500, 800, 475, 800, 300),
                Swipe("down", 500, 800, 500, 825, 300),
                Swipe("up", 500, 800, 500, 775, 300),
            )
        assertAll(
            past.map { swipe ->
                { assertEquals(Verdict.Allow, decide(swipe.call, SecurityLevel.CAUTIOUS, chat), swipe.what) }
            },
        )
    }

    @Test
    fun `a swipe past the slop that stays on the send button is judged as a tap on it, at every level`() {
        val swipes =
            listOf(
                Swipe("just past the slop, still on the button", 50, 425, 75, 425, 50),
                Swipe("farther than the slop, still on the button", 5, 410, 95, 445, 300),
                Swipe("ending past its edge, within the slop", 50, 425, 124, 474, 300),
            )
        val cells =
            SecurityLevel.entries.flatMap { level ->
                swipes.map { swipe ->
                    {
                        val tapped = decide(tap(swipe.x1, swipe.y1), level, chat)
                        assertEquals(tapped, decide(swipe.call, level, chat), "$level ${swipe.what}")
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `a tap on the send button asks at the guarded levels, so the swipes above are asked about too`() {
        val asks =
            listOf(SecurityLevel.CAUTIOUS, SecurityLevel.STANDARD).map { level ->
                {
                    val card = assertInstanceOf(Verdict.Confirm::class.java, decide(tap(50, 425), level, chat)).card
                    assertEquals(ConfirmReason.OUTWARD, card.reason, "$level")
                }
            }
        assertAll(asks)
    }

    @Test
    fun `a swipe that leaves the send button is still a swipe`() {
        // The last move of the first two is at 125.6 across and at 474.3 down: past the button's slop.
        val swipes =
            listOf(
                Swipe("past the slop beyond its right edge", 50, 425, 130, 425, 300),
                Swipe("past the slop below it", 50, 425, 50, 477, 300),
                Swipe("down the screen", 50, 425, 50, 900, 300),
            )
        val cells =
            swipes.flatMap { swipe ->
                listOf(
                    { assertEquals(IntentKind.NAVIGATE, kind(swipe.call, chat), swipe.what) },
                    { assertEquals(Verdict.Allow, decide(swipe.call, SecurityLevel.CAUTIOUS, chat), swipe.what) },
                )
            }
        assertAll(cells)
    }

    @Test
    fun `a send button that does not say it is clickable is pressed the same way`() {
        // A touch listener or a WebView takes touches without saying so: a tap there is judged by
        // the smallest element there, and so is a swipe that ends on it.
        val plain = screen(Fx.text("t1", "发送", box(0, 400, 100, 450)))
        val swipes =
            listOf(
                Swipe("farther than the slop, still on it", 5, 410, 95, 445, 300),
                Swipe("ending past its edge, within the slop", 50, 425, 124, 474, 300),
            )
        val cells =
            SecurityLevel.entries.flatMap { level ->
                swipes.map { swipe ->
                    {
                        val tapped = decide(tap(swipe.x1, swipe.y1), level, plain)
                        assertEquals(tapped, decide(swipe.call, level, plain), "$level ${swipe.what}")
                    }
                }
            }
        assertAll(
            listOf(
                {
                    val tapped = decide(tap(50, 425), SecurityLevel.STANDARD, plain)
                    val card = assertInstanceOf(Verdict.Confirm::class.java, tapped).card
                    assertEquals(ConfirmReason.OUTWARD, card.reason)
                },
                {
                    val leaving = Swipe("", 50, 425, 130, 425, 300).call
                    assertEquals(IntentKind.NAVIGATE, kind(leaving, plain), "leaving it")
                },
            ) + cells,
        )
    }

    @Test
    fun `the hard rules check what a held swipe may reach as a long press`() {
        // An icon of this app that only takes a long press, over a page that takes taps: a tap
        // reaches the page, a long press the icon too.
        val home =
            screen(
                el("e1", "桌面", bounds = box(0, 0, 999, 999)),
                el("e2", Fx.OWN_LABEL, bounds = box(0, 400, 100, 450), states = setOf(ElementState.LONG_CLICKABLE)),
                pkg = "com.android.launcher3",
            )
        val refused = { call: ToolCall ->
            assertInstanceOf(Verdict.Refuse::class.java, decide(call, SecurityLevel.AUTONOMOUS, home)).reason
        }
        val held = Swipe("", 5, 410, 95, 445, 300).call
        val quick = Swipe("", 5, 410, 95, 445, 299).call
        assertAll(
            { assertEquals("hard.own_app", refused(tap(50, 425, long = true))) },
            { assertEquals(Verdict.Allow, decide(tap(50, 425), SecurityLevel.AUTONOMOUS, home)) },
            { assertEquals("hard.own_app", refused(held)) },
            { assertEquals(Verdict.Allow, decide(quick, SecurityLevel.AUTONOMOUS, home)) },
        )
    }

    /**
     * An item over [outer] that only takes a long press: a tap there reaches [outer]. Inside it
     * ([child]), the item holds [outer] out of a long press's controls (policy-rules.md §2), so a
     * long press reaches the item alone; laid over it, both.
     */
    private fun overlaid(
        outer: String,
        inner: String,
        pkg: String = APP,
        child: Boolean = true,
    ): ScreenSnapshot =
        screen(
            el("e1", outer, bounds = box(0, 400, 150, 490)),
            el("e2", inner, bounds = box(20, 400, 100, 455), states = setOf(ElementState.LONG_CLICKABLE))
                .copy(parent = ElementRef("e1").takeIf { child }),
            pkg = pkg,
        )

    @Test
    fun `the hard rules check what a tap under a held swipe reaches as well as what a long press does`() {
        val launcher = "com.android.launcher3"
        val ownOuter = overlaid(Fx.OWN_LABEL, "更多", launcher)
        // Laid over, not inside: inside, the item's name is part of what a tap on the outer one says.
        val ownInner = overlaid("文件夹", Fx.OWN_LABEL, launcher, child = false)
        val reason = { call: ToolCall, on: ScreenSnapshot ->
            (decide(call, SecurityLevel.AUTONOMOUS, on) as? Verdict.Refuse)?.reason
        }
        val quick = Swipe("", 25, 425, 85, 425, 299).call
        val held = Swipe("", 25, 425, 85, 425, 450).call
        val slow = Swipe("", 25, 425, 85, 425, 5000).call
        // Move 18 of 312 (at 288 ms) is on the item, the last one far below both: only a long press.
        val away = Swipe("", 25, 425, 25, 900, 5000).call
        assertAll(
            { assertEquals("hard.own_app", reason(quick, ownOuter), "quick, this app outside") },
            { assertEquals("hard.own_app", reason(held, ownOuter), "held, this app outside") },
            { assertEquals("hard.own_app", reason(slow, ownOuter), "slow, this app outside") },
            { assertEquals("hard.own_app", reason(away, ownOuter), "only a long press, this app outside") },
            { assertEquals("hard.own_app", reason(away, ownInner), "only a long press, this app inside") },
            { assertEquals(null, reason(quick, ownInner), "quick, this app inside") },
            { assertEquals("hard.own_app", reason(held, ownInner), "held, this app inside") },
        )
    }

    @Test
    fun `a held swipe is judged as the tap it may still be, as well as the long press`() {
        val screen = overlaid("发送", "更多")
        val held = Swipe("", 25, 425, 85, 425, 450).call
        val quick = Swipe("", 25, 425, 85, 425, 299).call
        assertAll(
            { assertEquals(IntentKind.OUTWARD, kind(held, screen)) },
            { assertEquals(IntentKind.OUTWARD, kind(quick, screen)) },
            {
                val card = assertInstanceOf(Verdict.Confirm::class.java, decide(held, STANDARD, screen)).card
                assertEquals(ConfirmReason.OUTWARD, card.reason)
            },
        )
    }

    @Test
    fun `each press of a held swipe is judged by what that press may reach`() {
        // 62 steps: the last move, at (138.1, 479.1), is past the item's slop and on the button: a
        // tap there sends. Move 18, sent at 290 ms at (58.4, 441), is still on the item: a long press
        // there reaches the item alone.
        val screen = overlaid("发送", "更多")
        val held = Swipe("", 25, 425, 140, 480, 1000).call
        assertAll(
            { assertEquals(IntentKind.OUTWARD, kind(held, screen)) },
            {
                val card = assertInstanceOf(Verdict.Confirm::class.java, decide(held, STANDARD, screen)).card
                assertEquals(ConfirmReason.OUTWARD, card.reason)
            },
        )
    }

    @Test
    fun `a sideways swipe along a list row that ends on it still may delete the row`() {
        // It ends on the row it went down on, so it is also a tap on the row; the swipe asks more.
        val along = Swipe("along the row", 900, 450, 200, 450, 300).call
        assertAll(
            { assertEquals(IntentKind.NAVIGATE, kind(tap(900, 450), list), "the tap opens the chat") },
            { assertEquals(IntentKind.DELETE, kind(along, list), "the swipe") },
        )
    }

    @Test
    fun `a swipe held for the long-press time less the margin may be a long press, one let go before it a tap`() {
        val short = decide(tap(5, 410), SecurityLevel.STANDARD, list)
        val long = decide(tap(5, 410, long = true), SecurityLevel.STANDARD, list)
        assertAll(
            { assertEquals(Verdict.Allow, short, "a tap opens the chat") },
            {
                val card = assertInstanceOf(Verdict.Confirm::class.java, long).card
                assertEquals(ConfirmReason.DELETE, card.reason, "a long press deletes")
            },
            { assertEquals(short, decide(Swipe("", 5, 410, 95, 445, 299).call, STANDARD, list), "299 ms") },
            { assertEquals(long, decide(Swipe("", 5, 410, 95, 445, 300).call, STANDARD, list), "300 ms") },
        )
    }

    @Test
    fun `a slow swipe whose moves until the long-press time are still on the item is a long press`() {
        val long = decide(tap(50, 425, long = true), SecurityLevel.STANDARD, list)
        // 312 steps: the last move before 300 ms, move 18 at 288 ms, is at y = 452.4, within the
        // slop of the item.
        val slow = Swipe("", 50, 425, 50, 900, 5000).call
        // 62 steps: move 18 at 290 ms is at y = 562.9, off the item: a swipe down the row.
        val quicker = Swipe("", 50, 425, 50, 900, 1000).call
        assertAll(
            { assertEquals(long, decide(slow, SecurityLevel.STANDARD, list), "5000 ms") },
            { assertEquals(IntentKind.NAVIGATE, kind(quicker, list), "1000 ms") },
        )
    }
}
