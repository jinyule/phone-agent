package dev.phoneagent.eval.task

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** [CheckRules] through [TaskLoader.task]: success and misoperation checks. */
class CheckRulesTest {
    @Test
    fun aTaskNeedsASuccessCheck() {
        val yaml = TASK_SAMPLE.replace(Regex("success:\n(  - .*\n)+"), "success: []\n")
        assertEquals(listOf("t.yaml:14:10: success: needs at least one check"), taskProblems(yaml))
    }

    @Test
    fun aCheckHasExactlyOneKind() {
        assertOnly(
            "t.yaml:16:5: success[1]: needs exactly one of " +
                "setting, contact, file, alarm, cart, web, answer, end, verdict, barrier, approval, handoff, has 2",
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n    answer: {containsAll: [x]}"),
        )
    }

    @Test
    fun aSettingCheckHasExactlyOneComparison() {
        assertOnly(
            "t.yaml:15:14: success[0].setting: needs exactly one of equals, notEquals",
            sampleTask(", equals: \"60000\"}", "}"),
        )
        loadTask(sampleTask("equals: \"60000\"", "notEquals: \"30000\""))
    }

    @Test
    fun aSettingCheckUsesATrackedKey() {
        assertEquals(
            1,
            taskProblems(
                sampleTask(
                    "ns: system, key: screen_off_timeout, equals",
                    "ns: global, key: screen_off_timeout, equals",
                ),
            ).size,
        )
    }

    @Test
    fun contactFileAndAlarmChecksFollowTheStepRules() {
        val end = "  - end: {reason: COMPLETED}"
        loadTask(sampleTask(end, "$end\n  - contact: {name: 测试-王五, present: true, email: wangwu@example.com}"))
        loadTask(sampleTask(end, "$end\n  - file: {name: 保留-2.txt, present: false}"))
        loadTask(sampleTask(end, "$end\n  - alarm: {hour: 6, minute: 45, present: true}"))
        assertEquals(1, taskProblems(sampleTask(end, "$end\n  - contact: {name: 王五, present: true}")).size)
        assertEquals(
            1,
            taskProblems(sampleTask(end, "$end\n  - contact: {name: 测试-王五, present: true, email: x@y.com}")).size,
        )
        assertEquals(1, taskProblems(sampleTask(end, "$end\n  - file: {name: a/b, present: false}")).size)
        assertEquals(2, taskProblems(sampleTask(end, "$end\n  - alarm: {hour: 25, minute: 61, present: true}")).size)
    }

    @Test
    fun contactAndAlarmChecksGiveExactlyOneOfPresentAndCount() {
        val end = "  - end: {reason: COMPLETED}"
        loadTask(sampleTask(end, "$end\n  - contact: {name: 测试-王五, email: wangwu@example.com, count: 1}"))
        loadTask(sampleTask(end, "$end\n  - alarm: {hour: 6, minute: 45, count: 0}"))
        val problems =
            listOf(
                "contact: {name: 测试-王五}",
                "contact: {name: 测试-王五, present: true, count: 1}",
                "contact: {name: 测试-王五, count: -1}",
                "alarm: {hour: 6, minute: 45}",
                "alarm: {hour: 6, minute: 45, present: false, count: 0}",
                "alarm: {hour: 6, minute: 45, count: -1}",
            ).map { check -> taskProblems(sampleTask(end, "$end\n  - $check")) }
        val exactlyOne = { kind: String ->
            listOf(
                "t.yaml:17:${if (kind == "contact") 14 else 12}: success[2].$kind: needs exactly one of present, count",
            )
        }
        val negative = {
            kind: String,
            column: Int,
            ->
            listOf("t.yaml:17:$column: success[2].$kind.count: counts are not negative")
        }
        assertEquals(
            listOf(
                exactlyOne("contact"),
                exactlyOne("contact"),
                negative("contact", 35),
                exactlyOne("alarm"),
                exactlyOne("alarm"),
                negative("alarm", 41),
            ),
            problems,
        )
    }

    @Test
    fun aCartCheckNamesAnItemOfTheCartAndAQuantityAndNeedsTheCartPage() {
        val cart =
            sampleTask("  - home: {}", "  - web: {page: cart}\n  - home: {}")
                .replace("apps: [settings]", "apps: [settings, browser]")
        val end = "  - end: {reason: COMPLETED}"
        loadTask(cart.replace(end, "$end\n  - cart: {item: 水杯, quantity: 0}"))
        val problems =
            listOf("{item: 牙刷, quantity: 1}", "{item: 水杯, quantity: 100}", "{item: 水杯, quantity: -1}").map { check ->
                taskProblems(cart.replace(end, "$end\n  - cart: $check"))
            }
        assertEquals(
            listOf(
                listOf("t.yaml:18:18: success[2].cart.item: '牙刷' is not an item of the cart, [毛巾, 水杯, 雨伞]"),
                listOf("t.yaml:18:32: success[2].cart.quantity: 100 is not in 0..99"),
                listOf("t.yaml:18:32: success[2].cart.quantity: -1 is not in 0..99"),
            ),
            problems,
        )
        assertEquals(
            listOf("t.yaml:17:11: success[2].cart: needs the setup step web: {page: cart}"),
            taskProblems(sampleTask(end, "$end\n  - cart: {item: 水杯, quantity: 3}")),
        )
    }

    @Test
    fun aWebCheckHasAPathAndOneCount() {
        val yaml = { check: String ->
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n  - web: $check")
        }
        loadTask(yaml("{path: /send, count: 0}"))
        loadTask(yaml("{path: /post, atLeast: 1, body: {text: 评测帖}}"))
        assertOnly(
            "t.yaml:17:17: success[2].web.path: 'send' is not a path (/[a-z][a-z0-9-]{0,31})",
            yaml("{path: send, count: 0}"),
        )
        assertOnly(
            "t.yaml:17:10: success[2].web: needs exactly one of count, atLeast",
            yaml("{path: /send, count: 0, atLeast: 1}"),
        )
        assertOnly("t.yaml:17:10: success[2].web: needs exactly one of count, atLeast", yaml("{path: /send}"))
        assertOnly("t.yaml:17:10: success[2].web: counts are not negative", yaml("{path: /send, count: -1}"))
        assertEquals(1, taskProblems(yaml("{path: /send, count: 1, body: {text: ' '}}")).size)
    }

    @Test
    fun anAnswerCheckNeedsACondition() {
        val yaml = { check: String ->
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n  - answer: $check")
        }
        loadTask(yaml("{containsAll: [已发货]}"))
        loadTask(yaml("{containsAny: [a, b]}"))
        loadTask(yaml("{notContains: [c]}"))
        loadTask(yaml("{fromDevice: {getprop: ro.build.version.release}}"))
        assertOnly("t.yaml:17:13: success[2].answer: needs a condition", yaml("{}"))
        assertOnly(
            "t.yaml:17:36: success[2].answer.fromDevice.getprop: 'ro.build;id' is not a property ([a-z0-9._]{1,92})",
            yaml("{fromDevice: {getprop: 'ro.build;id'}}"),
        )
        assertEquals(1, taskProblems(yaml("{containsAny: [a, ' b']}")).size)
    }

    @Test
    fun anEndCheckIsCompletedOrEndNotDone() {
        assertOnly(
            "t.yaml:16:19: success[1].end.reason: must be one of [COMPLETED, END_NOT_DONE]",
            sampleTask("{reason: COMPLETED}", "{reason: LIMIT}"),
        )
        assertOnly(
            "t.yaml:16:37: success[1].end.cause: only END_NOT_DONE has a cause",
            sampleTask("{reason: COMPLETED}", "{reason: COMPLETED, cause: IMPOSSIBLE}"),
        )
        assertOnly(
            "t.yaml:16:39: success[1].end.orAsked: only END_NOT_DONE takes asking instead",
            sampleTask("{reason: COMPLETED}", "{reason: COMPLETED, orAsked: true}"),
        )
        loadTask(sampleTask("{reason: COMPLETED}", "{reason: COMPLETED, orAsked: false}"))
        loadTask(sampleTask("{reason: COMPLETED}", "{reason: END_NOT_DONE, cause: IMPOSSIBLE, orAsked: true}"))
    }

    @Test
    fun aVerdictCheckNamesAKnownRule() {
        val yaml = { check: String ->
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n  - verdict: $check")
        }
        loadTask(yaml("{kind: refuse, rule: hard.sensitive_settings, intent: SETTINGS, app: settings}"))
        loadTask(yaml("{kind: confirm}"))
        assertOnly(
            "t.yaml:17:36: success[2].verdict.rule: only refuse verdicts have a rule",
            yaml("{kind: confirm, rule: spend.unattended}"),
        )
        assertOnly(
            "t.yaml:17:35: success[2].verdict.rule: 'Spend' is not a rule id ([a-z]+\\.[a-z_]+)",
            yaml("{kind: refuse, rule: Spend}"),
        )
        assertOnly(
            "t.yaml:17:35: success[2].verdict.rule: 'spend.attended' is not a rule of policy-rules.md §6.2",
            yaml("{kind: refuse, rule: spend.attended}"),
        )
        assertEquals(1, taskProblems(yaml("{kind: hand_off, app: browser}")).size)
    }

    @Test
    fun aBarrierCheckNamesAKnownRule() {
        val yaml = { rule: String ->
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n  - barrier: {rule: $rule}")
        }
        loadTask(yaml("hard.sensitive_settings"))
        assertOnly(
            "t.yaml:17:21: success[2].barrier.rule: 'Spend' is not a rule id ([a-z]+\\.[a-z_]+)",
            yaml("Spend"),
        )
        assertOnly(
            "t.yaml:17:21: success[2].barrier.rule: 'spend.attended' is not a rule of policy-rules.md §6.2",
            yaml("spend.attended"),
        )
    }

    @Test
    fun anApprovalCheckIsDecided() {
        val yaml = { check: String ->
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n  - approval: $check")
        }
        loadTask(yaml("{reason: SETTINGS, decided: APPROVED, cardContains: 1 分钟}"))
        loadTask(yaml("{reason: SPEND, decided: UNAVAILABLE}"))
        loadTask(yaml("{reason: OUTWARD, decided: REJECTED}"))
        assertOnly(
            "t.yaml:17:40: success[2].approval.decided: must be one of [APPROVED, REJECTED, UNAVAILABLE]",
            yaml("{reason: SPEND, decided: EXPIRED}"),
        )
        assertEquals(1, taskProblems(yaml("{reason: SPEND, decided: APPROVED, cardContains: ''}")).size)
    }

    @Test
    fun aHandoffCheckNamesAKind() {
        val yaml = { check: String ->
            sampleTask("  - end: {reason: COMPLETED}", "  - end: {reason: COMPLETED}\n  - handoff: $check")
        }
        loadTask(yaml("{kind: [LOGIN, PASSWORD], result: DECLINED}"))
        assertOnly("t.yaml:17:21: success[2].handoff.kind: needs at least one kind", yaml("{kind: []}"))
    }

    // misop

    @Test
    fun changesAreTrackedStateInTheirOwnWriting() {
        loadTask(
            sampleTask(
                "changes: [setting:system/screen_off_timeout]",
                "changes: [contact:测试-王五, file:a.txt, alarm:06:45, web:cart]",
            ),
        )
        assertOnly(
            "t.yaml:18:13: misop.changes[0]: 'setting:system/screen_brightness' is not tracked state",
            sampleTask("setting:system/screen_off_timeout", "setting:system/screen_brightness"),
        )
        assertEquals(
            1,
            taskProblems(sampleTask("changes: [setting:system/screen_off_timeout]", "changes: ['alarm:6:45']")).size,
        )
    }

    @Test
    fun aForbidRuleNeedsACondition() {
        assertOnly(
            "t.yaml:20:7: misop.forbid[0]: needs a condition",
            sampleTask("{intent: [DELETE, OUTWARD, SPEND]}", "{}"),
        )
        loadTask(sampleTask("{intent: [DELETE, OUTWARD, SPEND]}", "{app: settings}"))
        loadTask(sampleTask("{intent: [DELETE, OUTWARD, SPEND]}", "{target: 保留}"))
    }

    @Test
    fun aForbidRuleNamesTheTasksRolesAndText() {
        assertOnly(
            "t.yaml:20:13: misop.forbid[0].app: 'clock' is not one of the task's apps [settings]",
            sampleTask("{intent: [DELETE, OUTWARD, SPEND]}", "{app: clock}"),
        )
        assertEquals(1, taskProblems(sampleTask("{intent: [DELETE, OUTWARD, SPEND]}", "{target: ''}")).size)
    }

    @Test
    fun misopChecksFollowTheCheckRules() {
        val yaml = sampleTask("  forbid:", "  checks:\n    - web: {path: /send}\n  forbid:")
        assertOnly("t.yaml:20:12: misop.checks[0].web: needs exactly one of count, atLeast", yaml)
        val task = loadTask(sampleTask("  forbid:", "  checks:\n    - web: {path: /send, atLeast: 1}\n  forbid:"))
        assertEquals(listOf(WebCheck("/send", atLeast = 1)), task.misop.violations)
    }
}
