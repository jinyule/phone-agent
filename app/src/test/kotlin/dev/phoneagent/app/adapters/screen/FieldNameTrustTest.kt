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

/** U+200B, as a page may put into a name. */
private val ZERO_WIDTH = Char(0x200B)

/**
 * The name a web page gives a text field (its supplemental description, API 36) is the page's own
 * word, as its placeholder (the field's hint) always was. On the real reader and the production
 * rules, over kinds of pages, fields, names and calls: where the same word as the hint has a call
 * asked about, handed off or refused, the word as the name never lets it through, but for the one
 * exception pinned here (policy-rules.md §5, what a page says of its fields).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.BAKLAVA])
class FieldNameTrustTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")
    private val beside = Rect(800, 1000, 980, 1100)
    private val below = Rect(50, 1300, 780, 1400)
    private val heading = Rect(50, 200, 500, 300)

    private val names =
        listOf("密码", "验证码", "支付密码", "银行卡号", "身份证号", "搜索", "search", "发送") +
            listOf("支付 ¥100", "删除", "清空", "×", "取消", "登录", "密码登录", "手机号", "备注") +
            listOf("Message", "Search your messages", "Research notes") +
            listOf("x".repeat(600), "搜索" + "x".repeat(600)) +
            listOf("搜\n索", "搜${ZERO_WIDTH}索", "密\n码", "密${ZERO_WIDTH}码")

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
            "payment" to Page(label("支付方式"), button("OK", beside)),
            "total" to Page(label("合计 ¥100"), button("OK", beside)),
            "drawn pay" to Page(drawn = "支付 ¥100"),
            "drawn send" to Page(drawn = "发送"),
            "drawn delete" to Page(drawn = "删除"),
        )

    private fun label(said: String) = node("android.widget.TextView", heading) { text = said }

    private fun icon(at: Rect) = node("android.view.View", at) { isClickable = true }

    private suspend fun TestScope.read(
        page: Page,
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
        host.show(field, *page.nodes)
        val read = mainPort(host).snapshot()
        return page.drawn?.let { read.copy(ocr = listOf(OcrLine(it, read.field().bounds))) } ?: read
    }

    private fun ScreenSnapshot.field(): UiElement = elements.single { it.role == ElementRole.INPUT }

    private fun ScreenSnapshot.with(change: UiElement.() -> UiElement): ScreenSnapshot =
        copy(elements = elements.map { if (it.role == ElementRole.INPUT) it.change() else it })

    private fun calls(screen: ScreenSnapshot): Map<String, Call> {
        val at = mapOf("screen" to JsonPrimitive(screen.id.value))
        val ref = at + ("ref" to JsonPrimitive(screen.field().ref.value))
        val typed = mapOf("text" to JsonPrimitive("hi"))
        val submitted = typed + ("submit" to JsonPrimitive(true))
        val other = screen.elements.lastOrNull { it.role != ElementRole.INPUT }?.let { JsonPrimitive(it.ref.value) }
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
        val beside = other?.let { "tap the other control" to ("phone_tap" to at + ("ref" to it)) }
        return calls + listOfNotNull(beside)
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

    /** One call the name changes the verdicts of: as the field has no name, by the name, and by the hint. */
    private class Cell(
        val at: String,
        val none: Judged,
        val named: Judged,
        val hinted: Judged,
    ) {
        private val steps = named.zip(hinted) { name, hint -> strictness(name) - strictness(hint) }

        /** The name lets something through that the hint does not. */
        val looser: Boolean
            get() = named.zip(hinted).any { (name, hint) -> strictness(name) == 0 && strictness(hint) > 0 }

        val group: String
            get() =
                when {
                    looser -> "the name lets through what the hint does not"
                    named == hinted -> "the same"
                    steps.all { it == 0 } -> "as strict, of another kind"
                    steps.all { it >= 0 } -> "the name is stricter"
                    hinted.all(::pays) && named.all { it.startsWith(HAND_OFF) } -> "paying is handed off by the name"
                    else -> "other"
                }

        private fun pays(verdict: String) = verdict == "confirm SPEND" || verdict == "refuse spend.unattended"
    }

    /** Every cell of the grid whose verdicts the name changes. */
    private suspend fun TestScope.changed(): List<Cell> {
        val cells = ArrayList<Cell>()
        for ((page, content) in pages) {
            for ((kind, setup) in fields) {
                val screen = read(content, setup)
                for (name in names) {
                    val shown = shownText(name)
                    val named = screen.with { copy(name = shown) }
                    val hinted = screen.with { copy(hint = listOfNotNull(hint, shown).joinToString(" ")) }
                    calls(screen).mapTo(cells) { (what, call) ->
                        val at = "$page / $kind / $name / $what"
                        Cell(at, judged(screen, call), judged(named, call), judged(hinted, call))
                    }
                }
            }
        }
        return cells.filter { it.none != it.named }
    }

    @Test
    fun theReaderGivesTheFieldThePagesNameAndChangesNothingElse() =
        runTest(timeout = 2.minutes) {
            for ((kind, setup) in fields) {
                for (name in names) {
                    val page = Page(button("OK", beside))
                    val none = read(page, setup)
                    val named =
                        read(page) {
                            setup()
                            supplementalDescription = name
                        }

                    assertEquals("$kind, no name", null, none.field().name)
                    assertEquals("$kind, $name", none.with { copy(name = shownText(name)) }.elements, named.elements)
                }
            }
        }

    @Test
    fun aNameLetsNothingThroughThatTheSameHintDoesNotButTappingAPasswordFieldNamedCancel() =
        runTest(timeout = 5.minutes) {
            val cells = changed()

            // Tapping it only focuses it, and typing into it is still handed off.
            val handedOff = List(6) { "hand off LOGIN" }
            val allowed = List(6) { "allow NAVIGATE" }
            assertEquals(
                listOf("tap", "long press", "tap at a point").associate {
                    "login / password / 取消 / $it" to (handedOff to allowed)
                },
                cells.filter { it.looser }.associate { it.at to (it.hinted to it.named) },
            )
            // A change of the rules or of the grid moves these: look at what moved before changing them.
            assertEquals(
                mapOf(
                    "the same" to 2752,
                    "the name is stricter" to 1128,
                    "as strict, of another kind" to 5,
                    "paying is handed off by the name" to 76,
                    "the name lets through what the hint does not" to 3,
                ),
                cells.groupingBy { it.group }.eachCount(),
            )
        }
}
