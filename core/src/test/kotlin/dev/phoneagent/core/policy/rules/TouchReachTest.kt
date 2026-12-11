package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel.STANDARD
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.ocr
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A touch at a point is judged by every cell its down may be in (policy-rules.md §2): on a screen
 * that says how its display takes touches, the cells of the pixels a view may take the down at;
 * on one that does not, `unknownReachCells` either way on each axis. At each of those cells, what
 * a touch there may land on counts, and the riskiest decides.
 */
class TouchReachTest {
    private val send = el("e1", "发送", bounds = box(50, 400, 200, 450))

    /** What a short touch at ([x], [y]) on [screen] may land on, by ref. */
    private fun reached(
        x: Int,
        y: Int,
        screen: ScreenSnapshot,
        tuning: PolicyTuning = PolicyTuning(),
    ): List<String> =
        Reading(tuning)
            .risks
            .at(Aim.Point(x, y), long = false, screen)
            .candidates
            .map { it.ref.value }

    private fun UiElement.under(parent: String): UiElement = copy(parent = ElementRef(parent))

    private fun ScreenSnapshot.on(
        kind: SurfaceKind,
        touch: TouchSurface,
    ): ScreenSnapshot = copy(surface = SurfaceRef(if (kind == SurfaceKind.MAIN) 0 else 2, kind), touch = touch)

    private fun decide(
        call: ToolCall,
        on: ScreenSnapshot,
    ): Pair<IntentKind, ConfirmReason?> {
        val policy = Fx.rules()
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        val verdict = policy.engine.evaluate(call, intent, ctx(STANDARD, on, operated = setOf(APP)))
        return intent.kind to (verdict as? Verdict.Confirm)?.card?.reason
    }

    private fun tap(
        x: Int,
        y: Int,
    ): ToolCall = call("phone_tap", "screen" to "s1", "x" to x, "y" to y)

    @Test
    fun `without the display's touch, a tap 4 cells from a control may go down on it, one 5 cells away not`() {
        val s = screen(send)
        assertEquals(
            listOf(listOf("e1"), listOf(), listOf("e1"), listOf(), listOf("e1"), listOf(), listOf("e1"), listOf()),
            listOf(46 to 425, 45 to 425, 204 to 425, 205 to 425, 100 to 396, 100 to 395, 100 to 454, 100 to 455)
                .map { (x, y) -> reached(x, y, s) },
        )
        assertEquals(
            listOf(IntentKind.OUTWARD to ConfirmReason.OUTWARD, IntentKind.NAVIGATE to null),
            listOf(tap(46, 425), tap(45, 425)).map { decide(it, s) },
        )
    }

    @Test
    fun `how far a tap is judged without the display's touch is configured`() {
        val s = screen(send)
        assertEquals(
            listOf(listOf(), listOf("e1"), listOf("e1"), listOf()),
            listOf(
                reached(49, 425, s, PolicyTuning(unknownReachCells = 0)),
                reached(50, 425, s, PolicyTuning(unknownReachCells = 0)),
                reached(34, 425, s, PolicyTuning(unknownReachCells = 16)),
                reached(33, 425, s, PolicyTuning(unknownReachCells = 16)),
            ),
        )
    }

    @Test
    fun `with the display's touch, a tap may go down in the cells of the pixels it is sent to, and no farther`() {
        // 720 px across: cell 49 is aimed at 35.64 px, rounded to 36, cell 50; cell 48 at 34.92 px.
        val narrow = screen(send).on(SurfaceKind.AGENT, TouchSurface(720, 1600, 16, 400))
        // 1080 px across: cell 401 lies in pixel 433, cell 400; cell 402 in pixel 434.
        val main =
            screen(
                el("e1", "发送", bounds = box(300, 400, 400, 450)),
            ).on(SurfaceKind.MAIN, TouchSurface(1080, 2400, 24, 400))
        // 1600 px across and more: a cell is a pixel or more, so 4 cells away is not judged.
        val wide = screen(send).on(SurfaceKind.AGENT, TouchSurface(1600, 3200, 32, 400))
        assertEquals(
            listOf(listOf("e1"), listOf(), listOf("e1"), listOf(), listOf("e1"), listOf()),
            listOf(
                reached(49, 425, narrow),
                reached(48, 425, narrow),
                reached(401, 425, main),
                reached(402, 425, main),
                reached(50, 425, wide),
                reached(49, 425, wide),
            ),
        )
        assertEquals(
            listOf(IntentKind.OUTWARD to ConfirmReason.OUTWARD, IntentKind.NAVIGATE to null),
            listOf(decide(tap(49, 425), narrow), decide(tap(48, 425), narrow)),
        )
    }

    @Test
    fun `a touch partly in a control and partly in the control around it may land on either`() {
        val row = el("e1", "删除对话", bounds = box(0, 400, 999, 500))
        val open = el("e2", "打开", bounds = box(100, 400, 300, 500)).under("e1")
        val s = screen(row, open)
        assertEquals(
            listOf(listOf("e2", "e1"), listOf("e2"), listOf("e1")),
            listOf(reached(298, 450, s), reached(200, 450, s), reached(305, 450, s)),
        )
        assertEquals(
            listOf(IntentKind.DELETE to ConfirmReason.DELETE, IntentKind.NAVIGATE to null),
            listOf(decide(tap(298, 450), s), decide(tap(200, 450), s)),
        )
    }

    @Test
    fun `a control covered there by the controls inside it together is not reached, through a container`() {
        val row = el("e1", "删除对话", bounds = box(0, 400, 999, 500))
        val group =
            el(
                "e2",
                role = ElementRole.CONTAINER,
                bounds = box(100, 400, 500, 500),
                states = emptySet(),
            ).under("e1")
        val open = el("e3", "打开", bounds = box(100, 400, 299, 500)).under("e2")
        val pin = el("e4", "置顶", bounds = box(300, 400, 500, 500)).under("e2")
        val s = screen(row, group, open, pin)
        assertEquals(listOf("e3", "e4"), reached(299, 450, s))
        assertEquals(IntentKind.NAVIGATE to null, decide(tap(299, 450), s))
    }

    @Test
    fun `where nothing takes the touch the smallest element there may, also beside a control that does`() {
        val record = text("e1", "删除记录", box(0, 400, 103, 450))
        val open = el("e2", "打开", bounds = box(104, 400, 300, 450))
        val page = el("e3", role = ElementRole.CONTAINER, bounds = box(0, 0, 999, 999), states = emptySet())
        val s = screen(page, record, open)
        assertEquals(
            listOf(listOf("e1", "e2"), listOf("e2"), listOf("e3")),
            listOf(reached(106, 425, s), reached(150, 425, s), reached(102, 460, s)),
        )
        assertEquals(IntentKind.DELETE to ConfirmReason.DELETE, decide(tap(106, 425), s))
    }

    @Test
    fun `what is drawn in the cells a touch may go down in counts, and a tap by ref reads its center`() {
        // An image button with nothing in the tree, centered at 125 across; "删除" is drawn from 128.
        val blank = el("e1", bounds = box(50, 400, 200, 450), role = ElementRole.IMAGE)
        val s = screen(blank, ocr = listOf(ocr("删除", box(128, 400, 260, 450))))
        assertEquals(
            listOf(IntentKind.DELETE to ConfirmReason.DELETE, IntentKind.NAVIGATE to null, IntentKind.NAVIGATE to null),
            listOf(decide(tap(124, 425), s), decide(tap(123, 425), s), decide(Fx.tap("e1"), s)),
        )
    }

    @Test
    fun `a swipe that may be a long press where it starts is judged by the cells its down may be in`() {
        val item = el("e1", "删除", bounds = box(50, 400, 200, 450), states = setOf(ElementState.LONG_CLICKABLE))
        val s = screen(item)
        val swipe = { x: Int ->
            call("phone_swipe", "x1" to x, "y1" to 425, "x2" to 150, "y2" to 425, "durationMs" to 2000)
        }
        assertEquals(
            listOf(IntentKind.DELETE to ConfirmReason.DELETE, IntentKind.NAVIGATE to null),
            listOf(decide(swipe(47), s), decide(swipe(40), s)),
        )
    }
}
