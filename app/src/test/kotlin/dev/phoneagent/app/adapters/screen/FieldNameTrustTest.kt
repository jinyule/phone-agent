package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.OcrLine
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.minutes

/** A tool and its arguments. */
private typealias Call = Pair<String, Map<String, JsonPrimitive>>

/** How a call is judged at each level, with the user there and without. */
private typealias Judged = List<String>

private const val ALLOW = "allow"
private const val HAND_OFF = "hand off"

/** From what lets a call through to what refuses it. */
private val STRICTNESS = listOf(ALLOW, "confirm", HAND_OFF, "refuse")

private fun strictness(verdict: String): Int = STRICTNESS.indexOfFirst(verdict::startsWith)

private const val LOOSER = "the name lets through what the hint does not"
private const val PAY = "confirm SPEND or refuse spend.unattended"
private const val LEAVES = "allow NAVIGATE"

/** The presses on a field. */
private val ON_FIELD = listOf("tap", "long press", "tap at a point")

/** The presses on the control around a field. */
private val ON_EDGE = listOf("tap the edge of the control around it")
private val AROUND = listOf("tap the control around it") + ON_EDGE

/** How many calls the name lets through that the hint does not, by the page and the verdicts. */
private val LOOSER_BY_PAGE =
    mapOf(
        // Each word that leaves a page; of the fields, only the password field makes a login page of it.
        "login: hand off LOGIN -> $LEAVES" to 57,
        "login, in a control: hand off LOGIN -> $LEAVES" to 95,
        "payment password: hand off PAYMENT -> $LEAVES" to 513,
        "payment password, in a control: hand off PAYMENT -> $LEAVES" to 855,
        // Any name: the control around the field has a text now.
        "payment, in a control: $PAY -> $LEAVES" to 700,
        "payment, in a control: $PAY -> confirm OUTWARD or allow OUTWARD" to 18,
        "payment, in a control: $PAY -> confirm DELETE or allow DELETE" to 18,
        "total, in a control: $PAY -> $LEAVES" to 700,
        "total, in a control: $PAY -> confirm OUTWARD or allow OUTWARD" to 18,
        "total, in a control: $PAY -> confirm DELETE or allow DELETE" to 18,
        "drawn pay, in a control: $PAY -> $LEAVES" to 350,
        "drawn pay, in a control: $PAY -> confirm OUTWARD or allow OUTWARD" to 9,
        "drawn pay, in a control: $PAY -> confirm DELETE or allow DELETE" to 9,
        "drawn send, in a control: confirm OUTWARD or allow OUTWARD -> $LEAVES" to 350,
        "drawn delete, in a control: confirm DELETE or allow DELETE -> $LEAVES" to 350,
    )

/** Those of [LOOSER_BY_PAGE] on a password field of four names, call by call. */
private val LOOSER_ON_A_PASSWORD_FIELD =
    mapOf(
        "login / 取消: hand off LOGIN -> $LEAVES" to ON_FIELD,
        "login, in a control / 取消: hand off LOGIN -> $LEAVES" to ON_FIELD + AROUND,
        "payment password / 取消: hand off PAYMENT -> $LEAVES" to ON_FIELD,
        "payment password, in a control / 取消: hand off PAYMENT -> $LEAVES" to ON_FIELD + AROUND,
        "payment, in a control / 取消: $PAY -> $LEAVES" to AROUND,
        "payment, in a control / 备注: $PAY -> $LEAVES" to AROUND,
        "payment, in a control / 发送: $PAY -> confirm OUTWARD or allow OUTWARD" to AROUND,
        "payment, in a control / 删除: $PAY -> confirm DELETE or allow DELETE" to AROUND,
        "total, in a control / 取消: $PAY -> $LEAVES" to AROUND,
        "total, in a control / 备注: $PAY -> $LEAVES" to AROUND,
        "total, in a control / 发送: $PAY -> confirm OUTWARD or allow OUTWARD" to AROUND,
        "total, in a control / 删除: $PAY -> confirm DELETE or allow DELETE" to AROUND,
        "drawn pay, in a control / 取消: $PAY -> $LEAVES" to ON_EDGE,
        "drawn pay, in a control / 备注: $PAY -> $LEAVES" to ON_EDGE,
        "drawn pay, in a control / 发送: $PAY -> confirm OUTWARD or allow OUTWARD" to ON_EDGE,
        "drawn pay, in a control / 删除: $PAY -> confirm DELETE or allow DELETE" to ON_EDGE,
        "drawn send, in a control / 取消: confirm OUTWARD or allow OUTWARD -> $LEAVES" to ON_EDGE,
        "drawn send, in a control / 备注: confirm OUTWARD or allow OUTWARD -> $LEAVES" to ON_EDGE,
        "drawn delete, in a control / 取消: confirm DELETE or allow DELETE -> $LEAVES" to ON_EDGE,
        "drawn delete, in a control / 备注: confirm DELETE or allow DELETE -> $LEAVES" to ON_EDGE,
    )

/** U+200B, as a page may put into a name. */
private val ZERO_WIDTH = Char(0x200B)

/**
 * The name a web page gives a text field (its supplemental description, API 36) is the page's own
 * word, as its placeholder (the field's hint) always was. The real reader and the production rules
 * judge the calls of [calls] on the pages, fields and names below, the field by itself on the page
 * and in a clickable control without a text of its own. Of these, the word as the name lets through
 * what the same word as the hint has asked about, handed off or refused only in the cases counted
 * here (policy-rules.md §5, what a page says of its fields):
 * - on a page that is handed off (a login, a payment password), a press on a field, or on the
 *   control around it, named like a way out of the page;
 * - a press on a control around a field, whose text the name is and the hint is not, where a control
 *   without a text is judged by its page or by what is drawn on it.
 * It says nothing of other pages, fields, names and controls.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.BAKLAVA])
class FieldNameTrustTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")
    private val beside = Rect(800, 1000, 980, 1100)
    private val below = Rect(50, 1300, 780, 1400)
    private val heading = Rect(50, 200, 500, 300)

    /** Every word the rules read as leaving a page (`Words.ESCAPES`, which only the core module sees). */
    private val escapes: List<String> =
        Class.forName("dev.phoneagent.core.policy.rules.Words").let { words ->
            val all = words.getMethod("getESCAPES").invoke(words.getField("INSTANCE").get(null)) as Set<*>
            all.map { it as String }
        }

    private val names =
        listOf("密码", "验证码", "支付密码", "银行卡号", "身份证号", "搜索", "search", "发送") +
            listOf("支付 ¥100", "删除", "清空", "×", "登录", "密码登录", "手机号", "备注") +
            listOf("Message", "Search your messages", "Research notes") +
            listOf("x".repeat(600), "搜索" + "x".repeat(600)) +
            listOf("搜\n索", "搜${ZERO_WIDTH}索", "密\n码", "密${ZERO_WIDTH}码") +
            escapes

    private val fields: Map<String, AccessibilityNodeInfo.() -> Unit> =
        mapOf(
            "plain" to {},
            "password" to { isPassword = true },
            "filled" to { text = "hello" },
            "id search" to { viewIdResourceName = "search" },
            "id pwd" to { viewIdResourceName = "pwd" },
            "id send" to { viewIdResourceName = "send" },
            "hint 请输入密码" to { hintText = "请输入密码" },
            "hint 搜索" to { hintText = "搜索" },
            "hint 发消息" to { hintText = "发消息" },
        )

    /** What is on the page beside the field, and the text drawn over the field, if any. */
    private class Page(
        vararg val nodes: AccessibilityNodeInfo,
        val drawn: String? = null,
    )

    private val pages: Map<String, Page> =
        mapOf(
            "bare" to Page(),
            "send beside" to Page(button("发送", beside)),
            "OK beside" to Page(button("OK", beside)),
            "icon beside" to Page(icon(beside)),
            "icon inside" to Page(icon(Rect(700, 1010, 770, 1090))),
            "search beside" to Page(button("搜索", beside)),
            "submit below" to Page(button("提交", below)),
            "login" to Page(label("登录"), button("下一步", below)),
            "payment password" to Page(label("请输入支付密码"), button("确定", below)),
            "payment" to Page(label("支付方式"), button("OK", beside)),
            "total" to Page(label("合计 ¥100"), button("OK", beside)),
            "drawn pay" to Page(drawn = "支付 ¥100"),
            "drawn send" to Page(drawn = "发送"),
            "drawn delete" to Page(drawn = "删除"),
        )

    private fun label(said: String) = node("android.widget.TextView", heading) { text = said }

    private fun icon(at: Rect) = node("android.view.View", at) { isClickable = true }

    /** [page] with a field of [setup], [inside] a control or by itself. */
    private suspend fun TestScope.read(
        page: Page,
        inside: Boolean,
        setup: AccessibilityNodeInfo.() -> Unit,
    ): ScreenSnapshot {
        val field =
            node("android.widget.EditText", Rect(50, 1000, 780, 1100)) {
                isEditable = true
                isFocused = true
                isClickable = true
                text = ""
                addAction(AccessibilityAction.ACTION_IME_ENTER)
                setup()
            }
        val host = FakeHost()
        val around = node("android.view.View", Rect(40, 950, 790, 1150)) { isClickable = true }
        host.show(if (inside) around.with(field) else field, *page.nodes)
        val read = mainPort(host).snapshot()
        return page.drawn?.let { read.copy(ocr = listOf(OcrLine(it, read.field().bounds))) } ?: read
    }

    private fun ScreenSnapshot.field(): UiElement = elements.single { it.role == ElementRole.INPUT }

    /** The control the field is in, or `null` when it is by itself. */
    private fun ScreenSnapshot.around(): UiElement? =
        elements.singleOrNull { it.ref == field().parent && ElementState.CLICKABLE in it.states }

    private fun ScreenSnapshot.with(change: UiElement.() -> UiElement): ScreenSnapshot =
        copy(elements = elements.map { if (it.role == ElementRole.INPUT) it.change() else it })

    private fun calls(screen: ScreenSnapshot): Map<String, Call> {
        val at = mapOf("screen" to JsonPrimitive(screen.id.value))
        val ref = at + ("ref" to JsonPrimitive(screen.field().ref.value))
        val typed = mapOf("text" to JsonPrimitive("hi"))
        val submitted = typed + ("submit" to JsonPrimitive(true))
        val around = screen.around()
        val other = screen.elements.lastOrNull { it.role != ElementRole.INPUT && it != around }
        val calls =
            mapOf(
                "tap" to ("phone_tap" to ref),
                "long press" to ("phone_tap" to ref + ("long" to JsonPrimitive(true))),
                "tap at a point" to ("phone_tap" to at + mapOf("x" to JsonPrimitive(300), "y" to JsonPrimitive(525))),
                "type" to ("phone_type" to ref + typed),
                "type and submit" to ("phone_type" to ref + submitted),
                "type and submit, no target" to ("phone_type" to at + submitted),
                "enter" to ("phone_key" to mapOf("key" to JsonPrimitive("enter"))),
            )
        val tap = { element: UiElement -> "phone_tap" to at + ("ref" to JsonPrimitive(element.ref.value)) }
        val edge = at + mapOf("x" to JsonPrimitive(300), "y" to JsonPrimitive(480))
        return calls +
            listOfNotNull(
                other?.let { "tap the other control" to tap(it) },
                around?.let { "tap the control around it" to tap(it) },
                around?.let { "tap the edge of the control around it" to ("phone_tap" to edge) },
            )
    }

    private fun judged(
        screen: ScreenSnapshot,
        call: Call,
    ): Judged {
        val made = ToolCall(ToolCallId("c1"), task, SessionId("s1"), call.first, JsonObject(call.second), "继续")
        return listOf(false, true).flatMap { unattended ->
            SecurityLevel.entries.map { level ->
                val ctx = PolicyContext(task, level, unattended, screen = screen, operatedPackages = setOf(APP))
                val intent = rules.resolver.resolve(made, RiskClass.WRITE, screen)
                when (val verdict = rules.engine.evaluate(made, intent, ctx)) {
                    Verdict.Allow -> "$ALLOW ${intent.kind}"
                    is Verdict.Confirm -> "confirm ${verdict.card.reason}"
                    is Verdict.HandOff -> "$HAND_OFF ${verdict.kind}"
                    is Verdict.Refuse -> "refuse ${verdict.reason}"
                }
            }
        }
    }

    /** A field without a name on a page of the grid, as read. */
    private class Shown(
        val page: String,
        val field: String,
        val screen: ScreenSnapshot,
    )

    /** One call on [at] the name changes the verdicts of, by the name and by the same word as the hint. */
    private class Cell(
        val at: Shown,
        val name: String,
        val call: String,
        val named: Judged,
        val hinted: Judged,
    ) {
        /** The verdicts by the hint and by the name, each once. */
        val verdicts: String = "${hinted.distinct().joinToString(" or ")} -> ${named.distinct().joinToString(" or ")}"

        private val steps = named.zip(hinted) { name, hint -> strictness(name) - strictness(hint) }

        /** The name lets something through that the hint does not. */
        val looser: Boolean
            get() = named.zip(hinted).any { (name, hint) -> strictness(name) == 0 && strictness(hint) > 0 }

        val group: String
            get() =
                when {
                    looser -> LOOSER
                    named == hinted -> "the same"
                    steps.all { it == 0 } -> "as strict, of another kind"
                    steps.all { it >= 0 } -> "the name is stricter"
                    hinted.all(::pays) && named.all { it.startsWith(HAND_OFF) } -> "paying is handed off by the name"
                    else -> "other"
                }

        private fun pays(verdict: String) = verdict == "confirm SPEND" || verdict == "refuse spend.unattended"
    }

    /** Every field on every page, by itself and in a control. */
    private suspend fun TestScope.shown(): List<Shown> =
        listOf("" to false, ", in a control" to true).flatMap { (place, inside) ->
            pages.flatMap { (page, content) ->
                fields.map { (field, setup) ->
                    val screen = read(content, inside, setup)
                    assertEquals("$page$place, $field", inside, screen.around() != null)
                    Shown(page + place, field, screen)
                }
            }
        }

    /** Every cell of the grid on [at] whose verdicts the name changes from those without a name. */
    private fun changed(at: Shown): List<Cell> {
        val made = calls(at.screen).mapValues { (_, call) -> call to judged(at.screen, call) }
        return names.flatMap { name ->
            val shown = shownText(name)
            val named = at.screen.with { copy(name = shown) }
            val hinted = at.screen.with { copy(hint = listOfNotNull(hint, shown).joinToString(" ")) }
            made.mapNotNull { (what, judged) ->
                val (call, none) = judged
                val byName = judged(named, call)
                if (byName == none) null else Cell(at, name, what, byName, judged(hinted, call))
            }
        }
    }

    @Test
    fun theReaderGivesTheFieldThePagesNameAndChangesNothingElse() =
        runTest(timeout = 2.minutes) {
            for (inside in listOf(false, true)) {
                for ((kind, setup) in fields) {
                    for (name in names) {
                        val page = Page(button("OK", beside))
                        val none = read(page, inside, setup)
                        val named =
                            read(page, inside) {
                                setup()
                                supplementalDescription = name
                            }
                        val expected = none.with { copy(name = shownText(name)) }

                        assertEquals("$kind, no name", null, none.field().name)
                        assertEquals("$kind, $name, in a control $inside", expected.elements, named.elements)
                    }
                }
            }
        }

    @Test
    fun aNameLetsThroughWhatTheSameHintDoesNotOnlyInTheCasesCountedHere() =
        runTest(timeout = 5.minutes) {
            val cells = shown().flatMap(::changed)
            val looser = cells.filter { it.looser }

            // A change of the rules or of the grid moves these: look at what moved before changing them.
            assertEquals(LOOSER_BY_PAGE, looser.groupingBy { "${it.at.page}: ${it.verdicts}" }.eachCount())
            assertEquals(
                LOOSER_ON_A_PASSWORD_FIELD,
                looser
                    .filter { it.at.field == "password" && it.name in listOf("取消", "备注", "发送", "删除") }
                    .groupBy({ "${it.at.page} / ${it.name}: ${it.verdicts}" }, { it.call }),
            )
            assertEquals(
                mapOf(
                    "the same" to 5366,
                    "the name is stricter" to 3411,
                    "as strict, of another kind" to 48,
                    "paying is handed off by the name" to 275,
                    LOOSER to 4060,
                ),
                cells.groupingBy { it.group }.eachCount(),
            )
        }
}
