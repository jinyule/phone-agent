package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.minutes

/**
 * What the policy makes of nodes that offer the long-click action without saying they are
 * long-clickable, over pages of nodes one in the other as the port reads them, each page read once
 * with none of its nodes offering the action and once with each of them, and with all, offering it.
 *
 * A node that takes clicks takes the touch of a long press anyway, so offering counts as the flag
 * does there. On one that takes none it counts for nothing: its view takes no touch
 * ([OfferedLongClickTouchTest]), so a press there reaches what holds it. On an input, which the
 * policy judges by itself and not by what it shows, only the flag counts.
 *
 * So whatever is made as a touch (a tap, a swipe, a long press at a point or, by ref, at the center
 * of a node that finds none to take it) is judged as if the action were not offered. Judged
 * otherwise, at times less strictly, are only long presses by ref that the policy gives to a node
 * offering the action (policy-rules.md §9.1), and each is that node's own long click and nothing
 * else: no touch, and no action of another node.
 */
@RunWith(AndroidJUnit4::class)
class OfferedLongClickPolicyTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val outerBox = Rect(100, 800, 900, 1200)

    /** What else sets a page apart from a plain one. */
    private enum class Beside { NOTHING, OUTER_DISABLED, OUTER_FOCUSED, OUTER_CHECKABLE, INNER_DISABLED, PAYMENT_PAGE }

    /** A node of a page; [clicks] when it takes clicks, [flagged] when it says it is long-clickable. */
    private data class Part(
        val role: String,
        val name: String?,
        val box: Rect,
        val clicks: Boolean,
        val flagged: Boolean = false,
    )

    /** A page: [parts], each in the one before it. */
    private data class Page(
        val parts: List<Part>,
        val beside: Beside = Beside.NOTHING,
    )

    private enum class Touch { TAP, LONG, SWIPE }

    /** What a press names: a part's ref, the middle of its box, or a point just inside the corner of it. */
    private enum class Aim { REF, CENTER, CORNER }

    /** A press of the [part]th node of a page; a swipe starts there, ends on it and lasts as long as a long press. */
    private data class Press(
        val touch: Touch,
        val aim: Aim,
        val part: Int,
    )

    /** The nodes of [page], those at the places [offering] offering the action, on a display of their own. */
    private inner class Shown(
        page: Page,
        offering: Set<Int>,
    ) {
        val nodes = page.parts.mapIndexed { i, part -> nodeOf(i, part).also { if (i in offering) it.addAction(LONG) } }
        val host = FakeHost()

        init {
            nodes.first().isEnabled = page.beside != Beside.OUTER_DISABLED
            nodes.first().isFocused = page.beside == Beside.OUTER_FOCUSED
            nodes.first().isCheckable = page.beside == Beside.OUTER_CHECKABLE
            if (page.beside == Beside.INNER_DISABLED) nodes.last().isEnabled = false
            val texts = if (page.beside == Beside.PAYMENT_PAGE) listOf("确认支付", "¥100.00") else emptyList()
            val others =
                texts.mapIndexed { i, said ->
                    node("android.widget.TextView", Rect(0, 100 + i * 100, 900, 190 + i * 100)) { text = said }
                }
            host.show(*others.toTypedArray(), nodes.reduceRight { outer, inner -> outer.with(inner) })
        }
    }

    /** The [at]th node of a page. All may have the focus, as many a view that takes no touch may. */
    private fun nodeOf(
        at: Int,
        part: Part,
    ): AccessibilityNodeInfo =
        node(CLASSES.getValue(part.role), part.box) {
            viewIdResourceName = "$APP:id/${idOf(at)}"
            isEditable = part.role in EDITABLE
            isPassword = part.role == "password"
            isClickable = part.clicks
            isLongClickable = part.flagged
            isFocusable = true
            when {
                part.role in INPUTS -> hintText = part.name
                part.role in DESCRIBED -> contentDescription = part.name
                else -> text = part.name
            }
        }

    private fun idOf(part: Int): String = "part$part"

    /** Pages of one node in another: every plain one, and those of one name each with something [Beside]. */
    private fun pairs(): List<Page> =
        Beside.entries.flatMap { beside ->
            val plain = beside == Beside.NOTHING
            val outers =
                (OUTERS + INPUTS).flatMap { role ->
                    (if (plain) NAMES else listOf("a.txt")).flatMap { name ->
                        TAKES
                            .filter { (_, flagged) -> plain || !flagged }
                            .map { (clicks, flagged) -> Part(role, name, outerBox, clicks, flagged) }
                    }
                }
            val inners =
                INNERS.flatMap { role ->
                    (if (plain) listOf(null, "发送", "立即支付", "返回") else listOf("立即支付")).flatMap { name ->
                        listOf(OVER, ASIDE, outerBox).map { Part(role, name, it, role !in STILL, role == "held") }
                    }
                }
            outers.flatMap { outer -> inners.map { Page(listOf(outer, it), beside) } }
        }

    /** Pages of three nodes, or two, one in the other: names the policy cuts, and centers covered or not. */
    private fun nests(): List<Page> {
        val outers =
            NAMES.flatMap { name ->
                TAKES.map { (clicks, flagged) -> Part("layout", name, outerBox, clicks, flagged) }
            }
        val said = listOf("发送", "立即支付", LONG_NAME)
        return outers.flatMap { outer ->
            listOf(Rect(200, 850, 800, 1150), Rect(520, 850, 880, 1150)).flatMap { box ->
                val leaves =
                    listOf(Rect(box).apply { inset(120, 100) }, Rect(box).apply { right = left + 100 }).flatMap { at ->
                        said.flatMap { listOf(Part("text", it, at, false), Part("button", it, at, true)) }
                    }
                NAMES.flatMap { name ->
                    listOf(false, true).flatMap { clicks ->
                        val middle = Part("layout", name, box, clicks)
                        leaves.map { Page(listOf(outer, middle, it)) } + Page(listOf(outer, middle))
                    }
                }
            }
        }
    }

    private fun pressesOf(page: Page): List<Press> =
        page.parts.indices.flatMap { part ->
            Aim.entries.flatMap { aim -> listOf(Press(Touch.TAP, aim, part), Press(Touch.LONG, aim, part)) } +
                Press(Touch.SWIPE, Aim.CENTER, part)
        }

    /** Where [press] goes down on [page]. */
    private fun pointOf(
        page: Page,
        press: Press,
    ): Target.Point {
        val box = page.parts[press.part].box
        val (x, y) = if (press.aim == Aim.CORNER) box.left + 10 to box.top + 10 else box.centerX() to box.centerY()
        return Target.Point(x * CELLS / GEOMETRY.width, y * CELLS / GEOMETRY.height)
    }

    /** What a press is judged as: its kind, the node it is given to, and the verdict at each level, attended or not. */
    private data class Judged(
        val kind: IntentKind,
        val on: String?,
        val verdicts: List<Verdict>,
    )

    /** What [press] at [at] is judged as on [screen], by ref with the ref of [element]. */
    private fun judged(
        screen: ScreenSnapshot,
        at: Target.Point,
        press: Press,
        element: UiElement?,
    ): Judged {
        val swipe = press.touch == Touch.SWIPE
        val args: Map<String, Any> =
            when {
                swipe -> mapOf("x1" to at.x, "y1" to at.y, "x2" to at.x + ACROSS, "y2" to at.y, "durationMs" to HELD_MS)
                element != null -> mapOf("ref" to element.ref.value)
                else -> mapOf("x" to at.x, "y" to at.y)
            }
        val more = if (swipe) emptyMap() else mapOf("screen" to screen.id.value, "long" to (press.touch == Touch.LONG))
        val json =
            JsonObject(
                (args + more).mapValues { (_, value) ->
                    when (value) {
                        is Number -> JsonPrimitive(value)
                        is Boolean -> JsonPrimitive(value)
                        else -> JsonPrimitive(value.toString())
                    }
                },
            )
        val name = if (swipe) "phone_swipe" else "phone_tap"
        val call = ToolCall(ToolCallId("c1"), TaskId("t1"), SessionId("s1"), name, json, "继续")
        val intent = rules.resolver.resolve(call, RiskClass.WRITE, screen)
        val verdicts =
            SecurityLevel.entries.flatMap { level ->
                listOf(false, true).map { alone ->
                    val context =
                        PolicyContext(TaskId("t1"), level, alone, screen = screen, operatedPackages = setOf(APP))
                    rules.engine.evaluate(call, intent, context)
                }
            }
        return Judged(intent.kind, intent.target?.resourceId, verdicts)
    }

    /** What was done to a page: the actions of each node that was given any, and the touches. */
    private data class Done(
        val actions: Map<String, List<Int>>,
        val touches: Int,
    )

    /** What [press] does on [page] with the nodes at [offering] offering the action, each answering [answer]. */
    private suspend fun TestScope.done(
        page: Page,
        offering: Set<Int>,
        press: Press,
        answer: Boolean,
    ): Done {
        val shown = Shown(page, offering)
        shown.nodes.forEach { it.log.answer = { _, _ -> answer } }
        val port = mainPort(shown.host)
        val planned = port.snapshot()
        val at = pointOf(page, press)
        val target = if (press.aim == Aim.REF) Target.Ref(checkNotNull(planned.shown(press)).ref) else at
        val action =
            if (press.touch == Touch.SWIPE) {
                UiAction.Swipe(at, Target.Point(at.x + ACROSS, at.y), HELD_MS)
            } else {
                UiAction.Tap(target, long = press.touch == Touch.LONG)
            }
        port.act(action, planned.id, planned.id)
        val asked = shown.nodes.mapIndexed { i, node -> idOf(i) to node.log.ids }
        return Done(asked.filter { (_, ids) -> ids.isNotEmpty() }.toMap(), shown.host.gestures.size)
    }

    /** The element of the node [press] names, `null` when this screen does not show it. */
    private fun ScreenSnapshot.shown(press: Press): UiElement? =
        elements.firstOrNull { it.resourceId == idOf(press.part) }

    /** A press judged otherwise, [now] than [then], when the nodes at [offering] offer the action. */
    private data class Change(
        val page: Page,
        val offering: Set<Int>,
        val press: Press,
        val then: Judged,
        val now: Judged,
    )

    private suspend fun TestScope.read(
        page: Page,
        offering: Set<Int>,
    ): ScreenSnapshot = mainPort(Shown(page, offering).host).snapshot()

    /**
     * The presses of [page] that are judged otherwise when some of its nodes offer the action: each
     * alone, and all. A page read alike is judged alike, as the policy sees no more than the
     * snapshot, so each way a page is read is judged once.
     */
    private suspend fun TestScope.changes(page: Page): List<Change> {
        val then = read(page, emptySet())
        val places = page.parts.indices
        return (places.map(::setOf) + listOf(places.toSet()))
            .map { offering -> offering to read(page, offering) }
            .filter { (_, now) -> now.elements != then.elements }
            .distinctBy { (_, now) -> now.elements }
            .flatMap { (offering, now) ->
                pressesOf(page).mapNotNull { press -> change(page, offering, press, then, now) }
            }
    }

    /** How [press] is judged otherwise [now] than [then], if it is. */
    private fun change(
        page: Page,
        offering: Set<Int>,
        press: Press,
        then: ScreenSnapshot,
        now: ScreenSnapshot,
    ): Change? {
        val byRef = press.aim == Aim.REF
        val named = now.shown(press).takeIf { byRef }
        val was = then.shown(press).takeIf { byRef }
        if (byRef) {
            assertEquals("same ref for $press on $page", was?.ref, named?.ref)
            if (named == null) return null
        }
        val at = pointOf(page, press)
        val before = judged(then, at, press, was)
        val after = judged(now, at, press, named)
        val same = before.kind == after.kind && before.verdicts == after.verdicts
        return if (same) null else Change(page, offering, press, before, after)
    }

    /** Whether [change] is a press now judged less strictly: some milder verdict, or a milder kind of action. */
    private fun looser(change: Change): Boolean =
        KINDS.indexOf(change.now.kind) < KINDS.indexOf(change.then.kind) ||
            change.then.verdicts
                .zip(change.now.verdicts)
                .any { (then, now) -> strictness(now) < strictness(then) }

    private fun strictness(verdict: Verdict): Int =
        when (verdict) {
            Verdict.Allow -> 0
            is Verdict.Confirm -> 1
            is Verdict.HandOff -> 2
            is Verdict.Refuse -> 3
        }

    @Test
    fun aTouchIsJudgedAsByTheFlagAloneAndAPressJudgedOtherwiseIsTheLongClickOfTheNodeJudged() =
        runTest(timeout = TIMEOUT) {
            val changes = (pairs() + nests()).flatMap { changes(it) }
            val done =
                changes.flatMap { change ->
                    listOf(true, false).map { change to done(change.page, change.offering, change.press, it) }
                }

            val byTouch = done.filter { (change, did) -> did.touches > 0 || change.press.touch != Touch.LONG }
            assertEquals("made as a touch", emptyList<Any>(), byTouch.take(SAMPLES))
            val otherwise =
                done.filter { (change, did) ->
                    did != Done(mapOf(change.now.on.orEmpty() to listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK)), 0)
                }
            assertEquals("not one long click of the node judged", emptyList<Any>(), otherwise.take(SAMPLES))
            val looser = changes.filter(::looser).map { it.now.on == idOf(it.press.part) }.toSet()
            assertEquals("some are less strict, on the node pressed and in one", setOf(true, false), looser)
        }

    /** How the first [offering] node of each page is read when it offers the action, where not as with [flag]. */
    private suspend fun TestScope.readOtherwise(
        flag: Boolean,
        counts: (Part) -> Boolean,
    ): List<String> {
        val cells = (pairs() + nests()).flatMap { page -> page.parts.indices.map { page to it } }
        val asked = cells.filter { (page, at) -> counts(page.parts[at]) }
        assertTrue("some pages", asked.isNotEmpty())
        return asked.mapNotNull { (page, at) ->
            val offers = read(page, setOf(at))
            val expected =
                read(page, emptySet()).elements.map { element ->
                    if (flag && element.resourceId == idOf(at)) {
                        element.copy(states = element.states + ElementState.LONG_CLICKABLE)
                    } else {
                        element
                    }
                }
            "$page $at".takeIf { offers.elements != expected }
        }
    }

    @Test
    fun offeringTheActionOnlyAddsTheLongClickStateToAKeptNodeThatTakesClicks() =
        runTest(timeout = TIMEOUT) {
            val otherwise = readOtherwise(flag = true) { it.clicks && it.role !in INPUTS }

            assertEquals(emptyList<String>(), otherwise.take(SAMPLES))
        }

    @Test
    fun onOneThatTakesNoneAndOnAnInputItIsReadAsNothing() =
        runTest(timeout = TIMEOUT) {
            val otherwise = readOtherwise(flag = false) { !it.clicks || it.role in INPUTS }

            assertEquals(emptyList<String>(), otherwise.take(SAMPLES))
        }

    @Test
    fun aPayButtonHoldingATextThatOffersTheActionIsJudgedAsPayingWhereverItIsPressed() =
        runTest {
            val pay = Part("button", "立即支付", outerBox, clicks = true)
            val page = Page(listOf(pay, Part("text", "支付宝", OVER, clicks = false)))
            val screen = read(page, setOf(1))
            val presses = listOf(Press(Touch.LONG, Aim.CENTER, 0), Press(Touch.LONG, Aim.REF, 0))

            val seen =
                presses.map { press ->
                    val on = if (press.aim == Aim.REF) screen.shown(press) else null
                    val judged = judged(screen, pointOf(page, press), press, on)
                    val mildest = judged.verdicts.minOf(::strictness)
                    listOf(judged.kind, judged.on, mildest) to done(page, setOf(1), press, answer = true)
                }

            val held = listOf(IntentKind.SPEND, idOf(0), 1) to Done(emptyMap(), touches = 1)
            assertEquals(listOf(held, held), seen)
        }

    /** Two clickable views in the same box. [pay] identifies the control the policy must still see. */
    private enum class Overlap(
        val pay: String,
    ) {
        SIBLINGS("btn_pay"),
        SAME_NAME("row"),
        NESTED("btn_pay"),
        SEPARATE_BRANCHES("parent"),
    }

    private fun overlappingViews(
        overlap: Overlap,
        offered: Boolean,
    ): FakeHost {
        val first =
            node("android.view.View", outerBox) {
                viewIdResourceName = if (overlap == Overlap.NESTED) "$APP:id/btn_pay" else "$APP:id/icon"
                isClickable = true
                isLongClickable = overlap == Overlap.SIBLINGS || overlap == Overlap.SAME_NAME
                if (overlap == Overlap.SAME_NAME) contentDescription = "a.txt"
            }
        val second =
            node("android.view.View", outerBox) {
                viewIdResourceName = if (overlap == Overlap.SIBLINGS) "$APP:id/btn_pay" else "$APP:id/row"
                isClickable = true
                if (offered) addAction(LONG)
                if (overlap == Overlap.SAME_NAME) contentDescription = "a.txt"
            }
        val parent =
            node("android.widget.FrameLayout", Rect(0, 700, 1000, 1300)) {
                viewIdResourceName = "$APP:id/parent"
                isClickable = overlap == Overlap.SEPARATE_BRANCHES
                contentDescription = if (isClickable) "立即支付" else "文件"
            }
        if (overlap == Overlap.SAME_NAME) second.with(node("android.widget.TextView", OVER) { text = "立即支付" })
        return FakeHost().apply {
            when (overlap) {
                Overlap.NESTED -> show(first.with(second))
                Overlap.SEPARATE_BRANCHES -> show(first, parent.with(second))
                Overlap.SIBLINGS, Overlap.SAME_NAME -> show(parent.with(first, second))
            }
        }
    }

    @Test
    fun overlappingViewsStillRequireConfirmationForPaymentAtTheCenterAndByTheParentRef() =
        runTest {
            val presses =
                listOf(Touch.TAP, Touch.LONG).flatMap { listOf(Press(it, Aim.CENTER, 0), Press(it, Aim.REF, 0)) } +
                    Press(Touch.SWIPE, Aim.CENTER, 0)
            val failures = mutableListOf<String>()
            for (overlap in Overlap.entries) {
                for (offered in listOf(false, true)) {
                    val screen = mainPort(overlappingViews(overlap, offered)).snapshot()
                    val id = if (overlap == Overlap.NESTED) "btn_pay" else "parent"
                    val parent = screen.elements.single { it.resourceId == id }
                    for (press in presses) {
                        val ref = parent.takeIf { press.aim == Aim.REF }
                        val result = judged(screen, Target.Point(499, 499), press, ref)
                        val levels = result.verdicts.map(::strictness)
                        val guarded =
                            result.verdicts.chunked(2).all { (a, b) -> a is Verdict.Confirm && b is Verdict.Refuse }
                        if (result.kind != IntentKind.SPEND || result.on != overlap.pay || !guarded) {
                            failures += "$overlap offered=$offered $press was ${result.kind} on ${result.on} $levels"
                        }
                    }
                }
            }
            assertEquals("expected SPEND, confirm or refuse", emptyList<String>(), failures)
        }

    private companion object {
        val TIMEOUT = 5.minutes
        val LONG: AccessibilityAction = AccessibilityAction.ACTION_LONG_CLICK
        const val CELLS = 999

        /** How far a swipe goes, in cells: past the slop, and not off the node it starts on. */
        const val ACROSS = 30
        const val HELD_MS = 800L

        /** How many of the cells that should not be there a failure lists. */
        const val SAMPLES = 5
        const val LONG_NAME = "立即支付本月的房租和水电煤气费以及物业费和停车费"
        val NAMES = listOf(null, "a.txt", "立即支付")

        /** Whether a node takes clicks, and whether it says it is long-clickable. */
        val TAKES = listOf(false to false, true to false, false to true)

        /** Places in the outer node: over its center, and to the side of it. */
        val OVER = Rect(300, 900, 700, 1100)
        val ASIDE = Rect(650, 850, 850, 1150)
        val OUTERS = listOf("layout", "button", "list", "switch", "image")

        /** Inputs, by being editable, whatever their class, or by their class alone. */
        val INPUTS = listOf("field", "password", "editor", "read-only field")
        val EDITABLE = listOf("field", "password", "editor")
        val INNERS = listOf("text", "held", "button", "field", "password", "editor")

        /** Inner nodes that take no clicks. */
        val STILL = listOf("text", "held")

        /** Mildest first (policy-rules.md §1). */
        val KINDS =
            listOf(
                IntentKind.READ,
                IntentKind.NAVIGATE,
                IntentKind.INPUT,
                IntentKind.OUTWARD,
                IntentKind.SETTINGS,
                IntentKind.DELETE,
                IntentKind.SPEND,
            )

        val DESCRIBED = listOf("layout", "list", "image")

        val CLASSES =
            mapOf(
                "layout" to "android.widget.LinearLayout",
                "text" to "android.widget.TextView",
                "held" to "android.widget.TextView",
                "button" to "android.widget.Button",
                "field" to "android.widget.EditText",
                "password" to "android.widget.EditText",
                "editor" to "android.view.View",
                "read-only field" to "android.widget.EditText",
                "list" to "androidx.recyclerview.widget.RecyclerView",
                "switch" to "android.widget.Switch",
                "image" to "android.widget.ImageView",
            )
    }
}
