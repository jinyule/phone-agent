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
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.minutes

/**
 * What the policy makes of a node that offers the long-click action without saying it is
 * long-clickable, over pages of one node in another as the port reads them. Each page is read three
 * times: the outer node takes no long click, offers the action, or has the flag as well.
 *
 * Offering counts as the flag does, but on an input, which the policy judges by itself and not by
 * what it shows: there only the flag counts, so offering changes nothing. Next to a node that takes
 * no long click, no tap and no press at a point is judged less strictly. A long press by ref is in
 * one case, on a button to the side of a node that offers the action (policy-rules.md §9.1): what is
 * judged, and pressed, is then the outer node, by its own long click and never by a touch, which
 * would have reached the button and clicked it.
 */
@RunWith(AndroidJUnit4::class)
class OfferedLongClickPolicyTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val outerBox = Rect(100, 800, 900, 1200)
    private val places =
        mapOf("center" to Rect(300, 900, 700, 1100), "side" to Rect(650, 850, 850, 1150), "same" to outerBox)

    /** How the outer node of a page takes long clicks. */
    private enum class Takes { NOT, OFFERS, FLAGGED }

    /** What else sets a page apart from a plain one. */
    private enum class Beside { NOTHING, OUTER_DISABLED, OUTER_FOCUSED, OUTER_CHECKABLE, INNER_DISABLED, PAYMENT_PAGE }

    /** A page: the outer node's role, name and whether it takes clicks, the inner one's role, name and place. */
    private data class Page(
        val outer: String,
        val outerName: String?,
        val clicks: Boolean,
        val inner: String,
        val innerName: String?,
        val place: String,
        val beside: Beside = Beside.NOTHING,
    )

    /** A press of a page's [node], "outer" or "inner": a long one or a tap, by ref or at the middle of its box. */
    private data class Press(
        val long: Boolean,
        val byRef: Boolean,
        val node: String,
    )

    private val presses =
        listOf(true, false).flatMap { long ->
            listOf(true, false).flatMap { byRef -> listOf("outer", "inner").map { Press(long, byRef, it) } }
        }

    /** The nodes of a page, on a display of their own. */
    private class Shown(
        val outer: AccessibilityNodeInfo,
        val inner: AccessibilityNodeInfo,
        others: List<AccessibilityNodeInfo>,
    ) {
        val host = FakeHost().apply { show(*others.toTypedArray(), outer.with(inner)) }
    }

    private fun part(
        id: String,
        role: String,
        name: String?,
        box: Rect,
    ): AccessibilityNodeInfo =
        node(CLASSES.getValue(role), box) {
            viewIdResourceName = "$APP:id/$id"
            isEditable = role == "field" || role == "password"
            isPassword = role == "password"
            when {
                role in INPUTS -> hintText = name
                role in DESCRIBED -> contentDescription = name
                else -> text = name
            }
        }

    private fun shown(
        page: Page,
        takes: Takes,
    ): Shown {
        val outer = part("outer", page.outer, page.outerName, outerBox)
        outer.isClickable = page.clicks
        if (takes != Takes.NOT) outer.addAction(AccessibilityAction.ACTION_LONG_CLICK)
        outer.isLongClickable = takes == Takes.FLAGGED
        val inner = part("inner", page.inner, page.innerName, places.getValue(page.place))
        inner.isClickable = page.inner in listOf("button", "field", "password")
        inner.isLongClickable = page.inner == "held"
        outer.isEnabled = page.beside != Beside.OUTER_DISABLED
        outer.isFocused = page.beside == Beside.OUTER_FOCUSED
        outer.isCheckable = page.beside == Beside.OUTER_CHECKABLE
        inner.isEnabled = page.beside != Beside.INNER_DISABLED
        val texts = if (page.beside == Beside.PAYMENT_PAGE) listOf("确认支付", "¥100.00") else emptyList()
        val others =
            texts.mapIndexed { i, said ->
                node("android.widget.TextView", Rect(0, 100 + i * 100, 900, 190 + i * 100)) { text = said }
            }
        return Shown(outer, inner, others)
    }

    /** The pages of [outers]: every one that is plain, and those of one name each with something [Beside]. */
    private fun pages(outers: List<String>): List<Page> =
        outers.flatMap { outer ->
            Beside.entries.flatMap { beside ->
                val plain = beside == Beside.NOTHING
                val outerNames = if (plain) listOf(null, "a.txt", "立即支付") else listOf("a.txt")
                val innerNames = if (plain) listOf(null, "发送", "立即支付", "返回") else listOf("立即支付")
                outerNames.flatMap { outerName ->
                    listOf(false, true).flatMap { clicks ->
                        listOf("text", "held", "button", "field", "password").flatMap { inner ->
                            innerNames.flatMap { innerName ->
                                places.keys.map { Page(outer, outerName, clicks, inner, innerName, it, beside) }
                            }
                        }
                    }
                }
            }
        }

    private fun boxOf(
        page: Page,
        node: String,
    ): Rect = if (node == "outer") outerBox else places.getValue(page.place)

    /** What [press] is judged as on [screen] at each security level; `null` when its node is not shown. */
    private fun judged(
        screen: ScreenSnapshot,
        page: Page,
        press: Press,
    ): List<Pair<IntentKind, Verdict>>? {
        val element = screen.elements.firstOrNull { it.resourceId == press.node } ?: return null
        val at = boxOf(page, press.node)
        val aim =
            if (press.byRef) {
                mapOf("ref" to JsonPrimitive(element.ref.value))
            } else {
                val across = at.centerX() * CELLS / GEOMETRY.width
                mapOf("x" to JsonPrimitive(across), "y" to JsonPrimitive(at.centerY() * CELLS / GEOMETRY.height))
            }
        val args = aim + mapOf("screen" to JsonPrimitive(screen.id.value), "long" to JsonPrimitive(press.long))
        val call = ToolCall(ToolCallId("c1"), TaskId("t1"), SessionId("s1"), "phone_tap", JsonObject(args), "继续")
        val intent = rules.resolver.resolve(call, RiskClass.WRITE, screen)
        return SecurityLevel.entries.map { level ->
            val context = PolicyContext(TaskId("t1"), level, false, screen = screen, operatedPackages = setOf(APP))
            intent.kind to rules.engine.evaluate(call, intent, context)
        }
    }

    /** Whether some level judges [now] less strictly than [then]: a milder verdict, or a milder kind of action. */
    private fun looser(
        then: List<Pair<IntentKind, Verdict>>,
        now: List<Pair<IntentKind, Verdict>>,
    ): Boolean =
        then.zip(now).any { (a, b) ->
            strictness(b.second) < strictness(a.second) || KINDS.indexOf(b.first) < KINDS.indexOf(a.first)
        }

    private fun strictness(verdict: Verdict): Int =
        when (verdict) {
            Verdict.Allow -> 0
            is Verdict.Confirm -> 1
            is Verdict.HandOff -> 2
            is Verdict.Refuse -> 3
        }

    /** Whether [press] is a long press by ref on a button of [page] that is not over the outer node's center. */
    private fun onAButtonBeside(
        page: Page,
        press: Press,
    ): Boolean =
        press == Press(long = true, byRef = true, node = "inner") && page.inner == "button" && page.place == "side"

    /**
     * What was done to the page's nodes by a long press by ref on [node], the outer one answering
     * [answer]: the actions of the outer node, those of the inner one, and the gestures.
     */
    private suspend fun TestScope.pressed(
        page: Page,
        node: String,
        answer: Boolean,
    ): Triple<List<Int>, List<Int>, Int> {
        val shown = shown(page, Takes.OFFERS)
        shown.outer.log.answer = { _, _ -> answer }
        val port = mainPort(shown.host)
        val planned = port.snapshot()
        val ref = planned.elements.single { it.resourceId == node }.ref
        port.act(UiAction.Tap(Target.Ref(ref), long = true), planned.id, planned.id)
        return Triple(shown.outer.log.ids, shown.inner.log.ids, shown.host.gestures.size)
    }

    /**
     * The presses of [page] judged less strictly when its outer node offers the action than when it
     * takes no long click.
     */
    private suspend fun TestScope.looserPresses(page: Page): List<Press> {
        val then = mainPort(shown(page, Takes.NOT).host).snapshot()
        val now = mainPort(shown(page, Takes.OFFERS).host).snapshot()
        return presses.filter { press ->
            val before = judged(then, page, press)
            val after = judged(now, page, press)
            before != null && after != null && looser(before, after)
        }
    }

    @Test
    fun onlyALongPressByRefOnAButtonBesideIsJudgedLessStrictlyAndNothingIsTouched() =
        runTest(timeout = TIMEOUT) {
            val looser = pages(OUTERS + INPUTS).flatMap { page -> looserPresses(page).map { page to it } }
            val otherwise = looser.filterNot { (page, press) -> onAButtonBeside(page, press) }
            val done =
                looser.flatMap { (page, press) -> listOf(true, false).map { pressed(page, press.node, it) } }.toSet()

            assertEquals(emptyList<Pair<Page, Press>>(), otherwise)
            assertEquals(OUTERS, looser.map { (page, _) -> page.outer }.distinct())
            assertEquals(setOf(OUTER_LONG_CLICK_ONLY), done)
        }

    @Test
    fun offeringTheActionIsReadAndJudgedAsTheFlagIs() =
        runTest(timeout = TIMEOUT) {
            assertEquals(emptyList<String>(), differing(OUTERS, Takes.FLAGGED))
        }

    @Test
    fun anInputOfferingItIsReadAndJudgedAsOneThatDoesNot() =
        runTest(timeout = TIMEOUT) {
            assertEquals(emptyList<String>(), differing(INPUTS, Takes.NOT))
        }

    /** The pages of [outers] whose outer node offers the action that are read or judged otherwise than with [other]. */
    private suspend fun TestScope.differing(
        outers: List<String>,
        other: Takes,
    ): List<String> =
        pages(outers).flatMap { page ->
            val offers = mainPort(shown(page, Takes.OFFERS).host).snapshot()
            val others = mainPort(shown(page, other).host).snapshot()
            val read = if (offers.elements == others.elements) emptyList() else listOf("$page: read otherwise")
            read + presses.filter { judged(offers, page, it) != judged(others, page, it) }.map { "$page $it" }
        }

    private companion object {
        val TIMEOUT = 5.minutes
        const val CELLS = 999
        val OUTERS = listOf("layout", "button", "list", "switch", "image")

        /** Inputs, by being editable or by their class alone. */
        val INPUTS = listOf("field", "password", "read-only field")
        val OUTER_LONG_CLICK_ONLY = Triple(listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK), emptyList<Int>(), 0)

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
                "read-only field" to "android.widget.EditText",
                "list" to "androidx.recyclerview.widget.RecyclerView",
                "switch" to "android.widget.Switch",
                "image" to "android.widget.ImageView",
            )
    }
}
