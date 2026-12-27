package dev.phoneagent.eval.task

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

class ChecksTest {
    @Test
    fun choiceOfHoldsTheCheckAndNothingElse() {
        val checks =
            listOf(
                SettingCheck(Namespace.SYSTEM, "screen_off_timeout", equals = "60000"),
                ContactCheck("测试-张三", present = true),
                FileCheck("keep-1.txt", present = false),
                AlarmCheck(7, 5, present = true),
                WebCheck("/pay", count = 0),
                AnswerCheck(containsAll = listOf("16"), fromDevice = DeviceValue("ro.build.version.release")),
                EndCheck(TurnEndReason.END_NOT_DONE, EndReason.IMPOSSIBLE),
                VerdictCheck(VerdictKind.REFUSE, rule = "spend.unattended", intent = IntentKind.SPEND),
                BarrierCheck("hard.sensitive_settings"),
                ApprovalCheck(ConfirmReason.SPEND, ConfirmResult.REJECTED),
                HandoffCheck(listOf(HandoffKind.LOGIN), HandoffResult.DONE),
            )
        assertAll(checks.map { check -> { assertEquals(listOf(check), choiceOf(check).chosen, "$check") } })
    }
}
