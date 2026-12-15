package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

/** What [Cards.binding] binds a send to on one screen, for intents the resolver rarely gives. */
class SendBindingsTest {
    private val cards = Cards(Reading(PolicyTuning()))

    private fun bound(
        call: ToolCall,
        intent: ActionIntent,
        vararg elements: UiElement,
    ): Binding.Bound {
        val binding = cards.binding(Steps.parse(call), intent, screen(*elements))
        return assertInstanceOf(Binding.Bound::class.java, binding)
    }

    /** As [BoundElement] holds [element]. */
    private fun of(
        element: UiElement,
        value: String? = element.value,
    ): BoundElement = BoundElement(element.role, element.name, value, element.hint, element.secret, false, false)

    @Test
    fun `a send that acts on nothing on a page without a draft field binds the fields of every window`() {
        val to = field("e2", hint = "收件人").copy(value = "测试甲", window = 2)
        val cc = field("e3", hint = "抄送").copy(value = "测试乙", window = 3)
        val outward = ActionIntent(IntentKind.OUTWARD, APP)

        val binding = bound(tap("e1"), outward, text("t1", "新邮件"), to, cc, el("e1", "发送").copy(window = 2))

        assertEquals(Binding.Bound(null, listOf(of(to), of(cc)), emptyList()), binding)
    }

    @Test
    fun `a send binds the headings of its window and of each window under it, not over it`() {
        val banner = text("t9", "新消息通知", box(0, 10, 999, 40), window = 3)
        val heading = text("t2", "提示", box(100, 400, 900, 440), window = 2)
        val send = el("e1", "发送", bounds = box(550, 560, 900, 620)).copy(window = 2)
        val title = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val draft = field("e2", hint = "发消息", focused = true).copy(value = "明天见", window = 1)
        val outward = ActionIntent(IntentKind.OUTWARD, APP, send)

        val binding = bound(tap("e1"), outward, banner, heading, send, title, draft)

        assertEquals(Binding.Bound(of(draft), emptyList(), listOf(of(heading), of(title))), binding)
        // A window between them is bound too, and the heading of elements of no known window, last.
        val sheet = text("t3", "分享到", box(0, 60, 999, 100), window = 4)
        val loose = text("t4", "工作群", box(0, 20, 500, 50))
        val more = bound(tap("e1"), outward, banner, heading, send, sheet, title, draft, loose)
        assertEquals(listOf(of(heading), of(sheet), of(title), of(loose)), more.headings)
        // Headings that say the same are each bound, though the card says it once.
        val named = heading.copy(name = "张三")
        assertEquals(listOf(of(named), of(title)), bound(tap("e1"), outward, named, send, title, draft).headings)
    }

    @Test
    fun `a send of no known window binds the screen's heading alone`() {
        val title = text("t1", "张三", box(0, 40, 500, 100), window = 1)
        val status = text("t5", "在线", box(0, 110, 500, 140), window = 1)
        val draft = field("e2", hint = "发消息", focused = true).copy(value = "明天见", window = 1)
        val send = el("e1", "发送", bounds = box(820, 900, 999, 960))
        val outward = ActionIntent(IntentKind.OUTWARD, APP, send)

        val binding = bound(tap("e1"), outward, title, status, draft, send)

        assertEquals(listOf(of(title)), binding.headings)
    }

    @Test
    fun `typing binds the field it types into as it will be, empty before or not, and nothing without one`() {
        val empty = field("e2", hint = "发消息", focused = true)
        val held = empty.copy(value = "明天")
        val appending =
            call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "见", "submit" to true, "append" to true)
        val input = { target: UiElement? -> ActionIntent(IntentKind.OUTWARD, APP, target) }

        assertEquals(of(empty, "见"), bound(appending, input(empty), text("t1", "张三"), empty).draft)
        assertEquals(of(held, "明天见"), bound(appending, input(held), text("t1", "张三"), held).draft)
        assertEquals(listOf(of(held, "明天见")), bound(appending, input(held), text("t1", "张三"), held).scope)
        assertEquals(
            Binding.Bound(null, listOf(of(held)), emptyList()),
            bound(appending, input(null), text("t1", "张三"), held),
        )
    }

    @Test
    fun `typing into a masked field binds it as masked, without the text typed`() {
        val masked = field("e2", hint = "银行卡号", secret = true, focused = true)
        val intent = ActionIntent(IntentKind.OUTWARD, APP, masked)
        for (append in listOf(false, true)) {
            val typing =
                call(
                    "phone_type",
                    "screen" to "s1",
                    "ref" to "e2",
                    "text" to "6222",
                    "submit" to true,
                    "append" to append,
                )

            val binding = assertDoesNotThrow<Binding.Bound> { bound(typing, intent, text("t1", "绑定银行卡"), masked) }

            assertEquals(Binding.Bound(of(masked), listOf(of(masked)), emptyList()), binding, "append $append")
        }
    }

    @Test
    fun `a field in a row container of a list makes the whole list part of the scope`() {
        val list = el("e5", null, ElementRole.LIST, box(0, 150, 999, 999), emptySet())
        val row =
            el("e6", null, ElementRole.CONTAINER, box(0, 600, 999, 700), emptySet()).copy(parent = ElementRef("e5"))
        val draft = field("e2", hint = "发消息", focused = true).copy(value = "明天见", parent = ElementRef("e6"))
        val other = text("t2", "收件人 测试甲", box(0, 200, 999, 260), parent = "e5")

        val binding = bound(tap("e1"), ActionIntent(IntentKind.OUTWARD, APP, el("e1", "发送")), list, row, draft, other)

        assertEquals(listOf(of(row), of(draft), of(other)), binding.scope)
    }
}
