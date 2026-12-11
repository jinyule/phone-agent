package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

class PolicyRuleIdsTest {
    @Test
    fun theFirstColumnOfTheRuleTableIsRead() {
        val markdown =
            """
            | 规则 | 何时 | 提示 |
            |---|---|---|
            | `hard.own_app` | 本 App | 离开 |
            | `spend.unattended` | 无人值守时花钱 | 不要换别的方式付 |
            Text with `call.no_screen` inline is not a row.
            | `not a rule` | x | y |
            | `x.y` | only one column
            """.trimIndent()
        assertEquals(setOf("hard.own_app", "spend.unattended"), PolicyRuleIds.parse(markdown))
    }

    @Test
    fun aDocumentWithoutRowsFails() {
        assertThrows<IllegalArgumentException> { PolicyRuleIds.parse("# 安全策略规则\n") }
    }

    @Test
    fun theDesignDocumentHasTheRefusalRules() {
        val document = File(System.getProperty("phoneagent.eval.policyRules")).readText()
        assertEquals(
            setOf(
                "hard.own_app",
                "hard.finance_app",
                "hard.system_app",
                "hard.sensitive_settings",
                "hard.app_management",
                "screen.unreadable",
                "spend.unattended",
                "call.no_screen",
                "call.stale_screen",
                "call.changed_at_execution",
                "call.changed_digits",
                "call.launch_package",
                "call.link_scheme",
                "call.swipe_in_place",
                "call.unresolved",
                "call.unknown_tool",
            ),
            PolicyRuleIds.parse(document),
        )
    }
}
