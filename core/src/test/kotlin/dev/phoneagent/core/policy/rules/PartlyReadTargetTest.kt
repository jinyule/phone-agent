package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.SecurityLevel.CAUTIOUS
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.intentOf
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/** A first action in an app still depends on the control's label when the card only names the page. */
class PartlyReadTargetTest {
    private val enter = call("phone_key", "key" to "enter")
    private val submit = call("phone_type", "screen" to "s1", "text" to "hi", "submit" to true)
    private val point = call("phone_tap", "screen" to "s1", "x" to 500, "y" to 230)

    private fun button(name: String) =
        el("e1", name, bounds = box(100, 200, 900, 260), states = Fx.CLICK + ElementState.FOCUSED)

    private fun search(
        ref: String,
        name: String,
    ) = field(ref, focused = true).copy(name = name)

    @Test
    fun `Enter without a focused target keeps its approval on the same partial read`() {
        val page = screen(text("t1", "首页", window = 1)).copy(partialWindows = setOf(1))
        val approved = Sends.approvedIn(enter, page, again(page, "s2"))
        assertEquals(Verdict.Allow, judge(enter, approved))
    }

    @TestFactory
    fun firstAction(): List<DynamicTest> =
        listOf(tap("e1"), point, enter).flatMap {
            checks(it, button("确定"), button("确定"), button("OK"))
        } +
            listOf(enter, submit).flatMap {
                checks(it, search("e2", "搜索联系人"), search("e9", "搜索联系人"), search("e9", "搜索商品"))
            }

    private fun checks(
        call: ToolCall,
        original: UiElement,
        same: UiElement,
        renamed: UiElement,
    ): List<DynamicTest> {
        fun page(control: UiElement) =
            screen(text("t1", "首页", box(0, 40, 500, 100), window = 1), control.copy(window = 1))
                .copy(partialWindows = setOf(1))

        val planned = page(original)
        val first = ctx(CAUTIOUS, planned)
        val whole = first.copy(screen = planned.copy(partialWindows = emptySet()))
        val normal = assertInstanceOf(Verdict.Confirm::class.java, judge(call, whole)).card
        assertEquals(ConfirmReason.FIRST_IN_APP to original.name, normal.reason to normal.target)
        val card = assertInstanceOf(Verdict.Confirm::class.java, judge(call, first)).card
        assertEquals(ConfirmReason.OUTWARD to true, card.reason to card.unverifiable)
        val approved = first.copy(approved = card, approvedOn = JudgedRead(planned, intentOf(call, planned)))
        val held = approved.copy(screen = again(page(same), "s2"))
        val action = "${original.name} ${call.name} ${call.args}"
        return listOf(
            dynamicTest("$action keeps its label") {
                assertEquals(Verdict.Allow, judge(call, held))
                assertEquals(Verdict.Allow, atExecution(call, held, again(page(same), "s3")))
            },
            dynamicTest("$action renamed on recheck") {
                val fresh = approved.copy(screen = again(page(renamed), "s2"))
                assertInstanceOf(Verdict.Confirm::class.java, judge(call, fresh))
            },
            dynamicTest("$action renamed at execution") {
                assertInstanceOf(Verdict.Confirm::class.java, atExecution(call, held, again(page(renamed), "s3")))
            },
        )
    }
}
