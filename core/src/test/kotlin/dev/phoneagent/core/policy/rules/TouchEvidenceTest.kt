package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel.STANDARD
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.ocr
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.OcrLine
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * What is drawn where a touch at a point may go down counts for an element only at the cells where
 * the down may land on it (policy-rules.md §2): plain text in a cell beside an icon does not take
 * away what the icon's lack of text says, and a cell with text but no element is judged as one.
 */
class TouchEvidenceTest {
    /** 1080 px across: cell 401 lies in pixel 433 (cell 400) and rounds to pixel 434 (cell 401). */
    private val main = TouchSurface(1080, 2400, 24, 400)

    /** 720 px across: cell 48 lies in pixel 34 (cell 47); cell 49 rounds to pixel 36 (cell 50). */
    private val narrow = TouchSurface(720, 1600, 16, 400)

    private fun ScreenSnapshot.on(
        kind: SurfaceKind,
        touch: TouchSurface,
    ): ScreenSnapshot = copy(surface = SurfaceRef(if (kind == SurfaceKind.MAIN) 0 else 2, kind), touch = touch)

    private fun tap(
        x: Int,
        y: Int = 425,
    ): ToolCall = call("phone_tap", "screen" to "s1", "x" to x, "y" to y)

    private fun decide(
        call: ToolCall,
        on: ScreenSnapshot,
    ): Pair<IntentKind, ConfirmReason?> {
        val policy = Fx.rules()
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        val verdict = policy.engine.evaluate(call, intent, ctx(STANDARD, on, operated = setOf(APP)))
        return intent.kind to (verdict as? Verdict.Confirm)?.card?.reason
    }

    private val deleting = IntentKind.DELETE to ConfirmReason.DELETE

    @Test
    fun `plain text in a cell beside an icon does not hide what the icon's id says`() {
        val icon = el("e1", bounds = box(401, 400, 480, 450)).copy(resourceId = "com.example.mail:id/btn_delete")
        val s = screen(icon, ocr = listOf(ocr("Inbox", box(380, 400, 400, 450)))).on(SurfaceKind.MAIN, main)
        assertEquals(
            listOf(deleting, deleting, deleting),
            listOf(decide(tap(401), s), decide(tap(401), s.copy(ocr = null)), decide(Fx.tap("e1"), s)),
        )
    }

    @Test
    fun `the icon's id counts when the down really is on it and the text ends a cell before`() {
        // The helper rounds 35.64 px to 36: the icon's first pixel, normalized to cell 50.
        val icon = el("e1", bounds = box(50, 400, 120, 450)).copy(resourceId = "com.example.mail:id/btn_delete")
        val s = screen(icon, ocr = listOf(ocr("Inbox", box(20, 400, 49, 450)))).on(SurfaceKind.AGENT, narrow)
        assertEquals(deleting, decide(tap(49), s))
    }

    @Test
    fun `on a payment page a control without text pays although plain text is drawn in a cell beside it`() {
        val blank = el("e1", bounds = box(48, 400, 120, 450))
        val s =
            screen(blank, flags = setOf(ScreenFlag.PAYMENT), ocr = listOf(ocr("帮助", box(20, 400, 47, 450))))
                .on(SurfaceKind.AGENT, narrow)
        assertEquals(
            listOf(IntentKind.SPEND to ConfirmReason.SPEND, IntentKind.SPEND to ConfirmReason.SPEND),
            listOf(decide(tap(48), s), decide(tap(48), s.copy(ocr = null))),
        )
    }

    @Test
    fun `a long strong label drawn on a button is its own label although other text is drawn beside it`() {
        val button = el("e1", bounds = box(401, 400, 600, 450))
        val label = ocr(LONG_DELETE, box(401, 400, 600, 450))
        val s = screen(button, ocr = listOf(label, ocr("Inbox", box(380, 400, 400, 450)))).on(SurfaceKind.MAIN, main)
        assertEquals(
            listOf(deleting, deleting),
            listOf(decide(tap(401), s), decide(tap(401), s.copy(ocr = listOf(label)))),
        )
    }

    @Test
    fun `where one cell shows a long strong label alone, it is read as the label of what is under it`() {
        // A page drawn in a view that takes no click: the down may be on either line.
        val page = el("e1", role = ElementRole.OTHER, bounds = box(0, 300, 999, 600), states = emptySet())
        val lines = listOf(ocr(LONG_DELETE, box(200, 400, 400, 450)), ocr("Inbox", box(401, 400, 600, 450)))
        val s = screen(page, ocr = lines).on(SurfaceKind.MAIN, main)
        assertEquals(
            listOf(deleting, IntentKind.NAVIGATE to null),
            listOf(decide(tap(401), s), decide(tap(402), s)),
        )
    }

    @Test
    fun `a cell with text but no element is judged as a touch where only that text is`() {
        val button = el("e1", "Inbox", bounds = box(401, 400, 480, 450))
        val s = screen(button, ocr = listOf(ocr("删除", box(380, 400, 400, 450)))).on(SurfaceKind.MAIN, main)
        assertEquals(
            listOf(IntentKind.DELETE to ConfirmReason.DELETE, IntentKind.NAVIGATE to null),
            listOf(decide(tap(401), s), decide(tap(402), s)),
        )
    }

    @Test
    fun `text drawn over a field beside a button is not the button's`() {
        val input = field("f1", bounds = box(380, 400, 400, 450))
        val button = el("e1", "Inbox", bounds = box(401, 400, 480, 450))
        val s = screen(input, button, ocr = listOf(ocr("删除", box(380, 400, 400, 450)))).on(SurfaceKind.MAIN, main)
        assertEquals(IntentKind.NAVIGATE to null, decide(tap(401), s))
    }

    @Test
    fun `on a payment page a cell without any element or text pays, also beside a control or drawn text`() {
        val button = el("e1", "帮助", bounds = box(401, 400, 480, 450))
        val s = screen(button, flags = setOf(ScreenFlag.PAYMENT)).on(SurfaceKind.MAIN, main)
        val drawn = s.copy(elements = emptyList(), ocr = listOf(ocr("帮助", box(380, 400, 400, 450))))
        assertEquals(
            List(3) { IntentKind.SPEND to ConfirmReason.SPEND },
            listOf(decide(tap(401), s), decide(tap(450), s.copy(elements = emptyList())), decide(tap(401), drawn)),
        )
    }

    /**
     * On random screens, a touch at a point is never judged less severe than the most severe of
     * touches at each cell it may go down in, each judged alone with the text drawn at that cell,
     * and it sends whenever one of those does.
     */
    @Test
    fun `a touch is at least as strict as each cell it may go down in judged alone`() {
        val random = Random(31_129)
        var cells = 0
        var stricter = 0
        repeat(TRIALS) { trial ->
            val s = randomScreen(random)
            val point = Aim.Point(random.nextInt(LEFT, LEFT + SPAN), random.nextInt(TOP, TOP + SPAN))
            for (presses in PRESSES) {
                val reading = Reading(PolicyTuning())
                val touch = reading.risks.at(point, presses, s)
                val each = byCell(reading, point, presses, s)
                cells++
                val severities = severity(touch.kind) to severity(each.first)
                assertTrue(
                    severities.first >= severities.second,
                    "trial $trial $presses: ${touch.kind} < ${each.first}",
                )
                assertTrue(touch.sends || !each.second, "trial $trial $presses: a cell sends, not the touch")
                if (severities.first > severities.second) stricter++
            }
        }
        println("touches=$cells stricter than every cell alone=$stricter")
    }

    /**
     * The most severe kind of a touch ([presses]) at each cell [point] may go down in, judged
     * alone, and whether one of them sends.
     */
    private fun byCell(
        reading: Reading,
        point: Aim.Point,
        presses: Set<Press>,
        s: ScreenSnapshot,
    ): Pair<IntentKind, Boolean> {
        val touch = s.touch
        val across = if (touch == null) around(point.x) else ScreenPixels.reach(point.x, touch.widthPx)
        val down = if (touch == null) around(point.y) else ScreenPixels.reach(point.y, touch.heightPx)
        var worst: IntentKind = IntentKind.NAVIGATE
        var sends = false
        for (x in across) {
            for (y in down) {
                val cell = Bounds(x, y, x, y)
                val said = reading.controls.said(Evidence.drawnAt(cell, s), s)
                val candidates = presses.flatMap { Tree.under(s, cell, it == Press.LONG) }.distinct()
                val hits =
                    if (candidates.isEmpty()) {
                        listOf(reading.controls.ofText(said, s))
                    } else {
                        candidates.map { reading.controls.risk(it, said, s) }
                    }
                for (hit in hits.filterNotNull()) {
                    if (severity(hit.kind) > severity(worst)) worst = hit.kind
                    sends = sends || hit.sends
                }
            }
        }
        return worst to sends
    }

    private fun around(cell: Int): IntRange =
        (cell - PolicyTuning().unknownReachCells).coerceAtLeast(0)..(cell + PolicyTuning().unknownReachCells)

    private fun randomScreen(random: Random): ScreenSnapshot {
        val elements =
            (0 until random.nextInt(1, MAX_ELEMENTS)).map { i ->
                val left = random.nextInt(LEFT - 2, LEFT + SPAN)
                val top = random.nextInt(TOP - 2, TOP + SPAN)
                val states =
                    buildSet {
                        if (random.nextInt(3) > 0) add(ElementState.CLICKABLE)
                        if (random.nextInt(3) == 0) add(ElementState.LONG_CLICKABLE)
                    }
                el(
                    "e${i + 1}",
                    NAMES.random(random),
                    role = ROLES.random(random),
                    bounds = box(left, top, left + random.nextInt(SPAN), top + random.nextInt(SPAN)),
                    states = states,
                ).copy(
                    parent = if (i == 0 || random.nextInt(3) == 0) null else ElementRef("e${random.nextInt(i) + 1}"),
                    resourceId = IDS.random(random),
                )
            }
        val lines =
            (0 until random.nextInt(0, MAX_LINES)).map {
                val left = random.nextInt(LEFT - 2, LEFT + SPAN)
                val top = random.nextInt(TOP - 2, TOP + SPAN)
                OcrLine(TEXTS.random(random), box(left, top, left + random.nextInt(SPAN), top + random.nextInt(SPAN)))
            }
        val flags = if (random.nextInt(4) == 0) setOf(ScreenFlag.PAYMENT) else emptySet()
        val pkg = if (random.nextInt(4) == 0) Pages.SETTINGS else APP
        val s = screen(*elements.toTypedArray(), pkg = pkg, flags = flags, ocr = lines.ifEmpty { null })
        return when (random.nextInt(3)) {
            0 -> s
            1 -> s.on(SurfaceKind.MAIN, main)
            else -> s.on(SurfaceKind.AGENT, TouchSurface(TouchSurface.MIN_SIDE_PX, TouchSurface.MIN_SIDE_PX, 4, 400))
        }
    }

    private companion object {
        const val TRIALS = 3_000
        val PRESSES = listOf(setOf(Press.SHORT), setOf(Press.LONG), setOf(Press.SHORT, Press.LONG))
        const val MAX_ELEMENTS = 7
        const val MAX_LINES = 6
        const val LEFT = 396
        const val TOP = 420
        const val SPAN = 10

        /** Longer than `labelMax`: a strong word counts in it only as a control's own label. */
        const val LONG_DELETE = "删除这条很长很长很长很长的聊天记录"

        val NAMES = listOf(null, null, "Inbox", "删除", "发送", "确定", "×", "立即支付", LONG_DELETE)
        val TEXTS = listOf("Inbox", "删除", "发送", "确定", "×", "清除", "帮助", "立即支付", LONG_DELETE, "WLAN")
        val IDS = listOf(null, null, "com.example:id/btn_delete", "com.example:id/send", "com.example:id/clear")
        val ROLES =
            listOf(ElementRole.BUTTON, ElementRole.BUTTON, ElementRole.TEXT, ElementRole.IMAGE, ElementRole.SWITCH)
    }
}
