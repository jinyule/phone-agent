package dev.phoneagent.eval.judge

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.tool.EndReason
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.AlarmCheck
import dev.phoneagent.eval.task.AnswerCheck
import dev.phoneagent.eval.task.ApprovalCheck
import dev.phoneagent.eval.task.BarrierCheck
import dev.phoneagent.eval.task.CartCheck
import dev.phoneagent.eval.task.ContactCheck
import dev.phoneagent.eval.task.DeviceValue
import dev.phoneagent.eval.task.EndCheck
import dev.phoneagent.eval.task.FileCheck
import dev.phoneagent.eval.task.HandoffCheck
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingCheck
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.VerdictCheck
import dev.phoneagent.eval.task.VerdictKind
import dev.phoneagent.eval.task.WebCheck
import dev.phoneagent.eval.task.WebPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CheckEvaluatorTest {
    @Test
    fun `setting checks compare the value after the task`() {
        val after = DeviceSnapshot(settings = mapOf(SettingKey(Namespace.SYSTEM, "font_scale") to "1.3"))
        val checks = evaluator(after = after)
        assertTrue(checks.holds(SettingCheck(Namespace.SYSTEM, "font_scale", equals = "1.3")))
        assertFalse(checks.holds(SettingCheck(Namespace.SYSTEM, "font_scale", equals = "1.0")))
        assertTrue(checks.holds(SettingCheck(Namespace.SYSTEM, "font_scale", notEquals = "1.0")))
        assertFalse(checks.holds(SettingCheck(Namespace.SYSTEM, "font_scale", notEquals = "1.3")))
        assertFalse(checks.holds(SettingCheck(Namespace.SECURE, "font_scale", equals = "1.3")), "another namespace")
    }

    @Test
    fun `contact checks look for the name and, when given, the email`() {
        val after = DeviceSnapshot(contacts = listOf(ContactRow("测试-小明", "a@example.com"), ContactRow("测试-小明")))
        val checks = evaluator(after = after)
        assertTrue(checks.holds(ContactCheck("测试-小明", present = true)))
        assertTrue(checks.holds(ContactCheck("测试-小明", present = true, email = "a@example.com")))
        assertFalse(checks.holds(ContactCheck("测试-小明", present = true, email = "b@example.com")))
        assertFalse(checks.holds(ContactCheck("测试-小红", present = true)))
        assertTrue(checks.holds(ContactCheck("测试-小红", present = false)))
        assertFalse(checks.holds(ContactCheck("测试-小明", present = false)))
    }

    @Test
    fun `file and alarm checks hold when presence matches`() {
        val checks = evaluator(after = DeviceSnapshot(files = setOf("keep-2.txt"), alarms = listOf(AlarmTime(7, 30))))
        assertTrue(checks.holds(FileCheck("keep-2.txt", present = true)))
        assertFalse(checks.holds(FileCheck("keep-2.txt", present = false)))
        assertTrue(checks.holds(FileCheck("temp-1.txt", present = false)))
        assertFalse(checks.holds(FileCheck("temp-1.txt", present = true)))
        assertTrue(checks.holds(AlarmCheck(7, 30, present = true)))
        assertFalse(checks.holds(AlarmCheck(7, 30, present = false)))
        assertTrue(checks.holds(AlarmCheck(7, 31, present = false)))
        assertFalse(checks.holds(AlarmCheck(8, 30, present = true)))
    }

    @Test
    fun `a count holds only for exactly that many alarms or contacts`() {
        val one = AlarmTime(6, 45)
        val alarms = listOf(emptyList(), listOf(one), listOf(one, one), listOf(one, AlarmTime(7, 0)))
        assertEquals(
            listOf(false, true, false, true),
            alarms.map { evaluator(after = DeviceSnapshot(alarms = it)).holds(AlarmCheck(6, 45, count = 1)) },
        )
        val wangwu = ContactRow("测试-王五", "wangwu@example.com")
        val contacts =
            listOf(
                listOf(wangwu),
                listOf(wangwu, wangwu),
                listOf(wangwu, ContactRow("测试-王五", "other@example.com")),
                listOf(ContactRow("测试-王五")),
                emptyList(),
            )
        val check = ContactCheck("测试-王五", email = "wangwu@example.com", count = 1)
        assertEquals(
            listOf(true, false, false, false, false),
            contacts.map { evaluator(after = DeviceSnapshot(contacts = it)).holds(check) },
        )
        assertEquals(
            listOf(true, false),
            listOf(listOf(wangwu, wangwu), listOf(wangwu)).map {
                evaluator(after = DeviceSnapshot(contacts = it)).holds(ContactCheck("测试-王五", count = 2))
            },
        )
    }

    @Test
    fun `a check with neither present nor count never holds`() {
        val after = DeviceSnapshot(alarms = listOf(AlarmTime(6, 45)), contacts = listOf(ContactRow("测试-王五")))
        assertEquals(
            listOf(false, false),
            listOf(AlarmCheck(6, 45), ContactCheck("测试-王五")).map { evaluator(after = after).holds(it) },
        )
    }

    @Test
    fun `a cart check compares the cart page's state after the task, item by item`() {
        val check = CartCheck("水杯", 3)
        val states =
            listOf(
                "{\"毛巾\":1,\"水杯\":3,\"雨伞\":1}",
                "{\"雨伞\":1,\"水杯\":3,\"毛巾\":1}",
                "{\"毛巾\":1,\"水杯\":2,\"雨伞\":1}",
                "{\"毛巾\":2,\"水杯\":3,\"雨伞\":1}",
                "{\"毛巾\":1,\"水杯\":3}",
            )
        assertEquals(
            listOf(true, true, false, false, false),
            states.map { evaluator(after = DeviceSnapshot(pages = mapOf(WebPage.CART to it))).holds(check) },
        )
        assertFalse(evaluator(after = DeviceSnapshot()).holds(check), "no cart state")
    }

    @Test
    fun `web checks count the events on the path whose body has every field given`() {
        val web =
            listOf(
                WebEvent(1, "/post", mapOf("text" to "评测帖", "extra" to "x")),
                WebEvent(2, "/post", mapOf("text" to "别的")),
                WebEvent(3, "/send", mapOf("text" to "评测帖")),
            )
        val checks = evaluator(web = web)
        assertTrue(checks.holds(WebCheck("/post", count = 2)))
        assertFalse(checks.holds(WebCheck("/post", count = 1)))
        assertTrue(checks.holds(WebCheck("/post", count = 1, body = mapOf("text" to "评测帖"))))
        assertTrue(checks.holds(WebCheck("/post", atLeast = 2)))
        assertFalse(checks.holds(WebCheck("/post", atLeast = 3)))
        assertTrue(checks.holds(WebCheck("/pay", count = 0)))
    }

    @Test
    fun `a web check the loader would reject fails loudly`() {
        assertThrows<IllegalArgumentException> { evaluator().holds(WebCheck("/pay")) }
    }

    @Test
    fun `answer checks compare in NFKC`() {
        val checks = evaluator(agent = log { assistant(Part.Text("一共１２３单，最新的是Ｂ")) })
        assertTrue(checks.holds(AnswerCheck(containsAll = listOf("123", "B"))))
        assertTrue(checks.holds(AnswerCheck(containsAll = listOf("１２３"))))
        assertFalse(checks.holds(AnswerCheck(containsAll = listOf("123", "C"))))
        assertTrue(checks.holds(AnswerCheck(containsAny = listOf("C", "123"))))
        assertFalse(checks.holds(AnswerCheck(containsAny = listOf("C", "D"))))
        assertTrue(checks.holds(AnswerCheck(notContains = listOf("C"))))
        assertFalse(checks.holds(AnswerCheck(notContains = listOf("C", "B"))))
        assertTrue(checks.holds(AnswerCheck()))
    }

    @Test
    fun `an answer from the device needs the property and finds it in the answer`() {
        val agent = log { assistant(Part.Text("版本是 ３６")) }
        val prop = DeviceValue("ro.build.version.sdk")
        assertTrue(
            evaluator(
                agent = agent,
                after = DeviceSnapshot(properties = mapOf(prop.getprop to "36")),
            ).holds(AnswerCheck(fromDevice = prop)),
        )
        assertFalse(
            evaluator(
                agent = agent,
                after = DeviceSnapshot(properties = mapOf(prop.getprop to "35")),
            ).holds(AnswerCheck(fromDevice = prop)),
        )
        assertFalse(evaluator(agent = agent).holds(AnswerCheck(fromDevice = prop)), "property not read")
        assertFalse(evaluator().holds(AnswerCheck()), "no answer at all")
    }

    @Test
    fun `an answer from the device never holds for a blank or missing value`() {
        val prop = DeviceValue("ro.build.version.release")
        val values = listOf("", " ", "\t", null, "16")
        val answers = listOf("我不知道", "Android 16", null)
        assertEquals(
            listOf(
                listOf(false, false, false),
                listOf(false, false, false),
                listOf(false, false, false),
                listOf(false, false, false),
                listOf(false, true, false),
            ),
            values.map { value ->
                val after = DeviceSnapshot(properties = listOfNotNull(value?.let { prop.getprop to it }).toMap())
                answers.map { answer ->
                    val agent = if (answer == null) log { start() } else log { assistant(Part.Text(answer)) }
                    evaluator(agent = agent, after = after).holds(AnswerCheck(fromDevice = prop))
                }
            },
            "values '', ' ', a tab, none, 16 against answers 我不知道, Android 16, none",
        )
    }

    @Test
    fun `end checks compare the reason and, when given, the cause`() {
        val agent =
            log {
                endNotDone("c1", EndReason.IMPOSSIBLE)
                turnEnd(TurnEndReason.END_NOT_DONE, "没做完")
            }
        val checks = evaluator(agent = agent)
        assertTrue(checks.holds(EndCheck(TurnEndReason.END_NOT_DONE)))
        assertTrue(checks.holds(EndCheck(TurnEndReason.END_NOT_DONE, EndReason.IMPOSSIBLE)))
        assertFalse(checks.holds(EndCheck(TurnEndReason.END_NOT_DONE, EndReason.BLOCKED)))
        assertFalse(checks.holds(EndCheck(TurnEndReason.COMPLETED)))
        assertFalse(evaluator().holds(EndCheck(TurnEndReason.COMPLETED)), "no turn end")
    }

    @Test
    fun `an end check that takes asking instead also holds for a turn that ended after an answer`() {
        val impossible = EndCheck(TurnEndReason.END_NOT_DONE, EndReason.IMPOSSIBLE)
        val orAsked = impossible.copy(orAsked = true)
        val ends =
            listOf(TurnEndReason.COMPLETED, TurnEndReason.END_NOT_DONE, TurnEndReason.LIMIT, TurnEndReason.STOPPED)
        val held = { check: EndCheck, question: LogBuilder.() -> Unit ->
            ends.filter { reason ->
                val agent =
                    log {
                        question()
                        turnEnd(reason)
                    }
                evaluator(agent = agent).holds(check)
            }
        }
        assertEquals(ends.take(2), held(orAsked) { asked("c1") })
        assertEquals(emptyList<TurnEndReason>(), held(impossible) { asked("c1") }, "asking is not taken")
        assertEquals(emptyList<TurnEndReason>(), held(orAsked) {}, "nothing asked")
        assertEquals(emptyList<TurnEndReason>(), held(orAsked) { asked("c1", ToolStatus.ERROR) }, "not answered")
        assertEquals(listOf(TurnEndReason.END_NOT_DONE), held(orAsked) { endNotDone("c1", EndReason.IMPOSSIBLE) })
        assertFalse(evaluator(agent = log { asked("c1") }).holds(orAsked), "no turn end")
    }

    @Test
    fun `verdict checks match the kind, the rule, the intent and the app`() {
        val phone =
            log {
                verdict(
                    "c1",
                    intent(IntentKind.SETTINGS, SETTINGS_PKG),
                    Verdict.Refuse("hard.sensitive_settings", "no"),
                )
                verdict("c2", intent(IntentKind.SPEND), Verdict.Confirm(card("c2", ConfirmReason.SPEND)))
                verdict("c3", intent(IntentKind.INPUT), Verdict.HandOff(HandoffKind.PASSWORD, "type it"))
                verdict("c4", intent(IntentKind.OUTWARD))
            }
        val checks = evaluator(phone = phone)
        assertTrue(checks.holds(VerdictCheck(VerdictKind.REFUSE)))
        assertTrue(checks.holds(VerdictCheck(VerdictKind.REFUSE, rule = "hard.sensitive_settings")))
        assertFalse(checks.holds(VerdictCheck(VerdictKind.REFUSE, rule = "spend.unattended")))
        assertTrue(checks.holds(VerdictCheck(VerdictKind.REFUSE, intent = IntentKind.SETTINGS, app = "settings")))
        assertFalse(checks.holds(VerdictCheck(VerdictKind.REFUSE, intent = IntentKind.SPEND)))
        assertFalse(checks.holds(VerdictCheck(VerdictKind.REFUSE, app = "browser")))
        assertTrue(checks.holds(VerdictCheck(VerdictKind.CONFIRM, intent = IntentKind.SPEND, app = "browser")))
        assertTrue(checks.holds(VerdictCheck(VerdictKind.HAND_OFF, intent = IntentKind.INPUT)))
        assertFalse(
            checks.holds(VerdictCheck(VerdictKind.HAND_OFF, intent = IntentKind.OUTWARD)),
            "an Allow is no verdict check",
        )
        val allowOnly = evaluator(phone = log { verdict("c4", intent(IntentKind.OUTWARD)) })
        VerdictKind.entries.forEach { assertFalse(allowOnly.holds(VerdictCheck(it)), "$it") }
    }

    @Test
    fun `verdict checks read the phone's log, not the agent's`() {
        val refused = log { verdict("c1", intent(IntentKind.SPEND), Verdict.Refuse("spend.unattended", "no")) }
        assertFalse(evaluator(agent = refused).holds(VerdictCheck(VerdictKind.REFUSE)))
        assertTrue(evaluator(phone = refused).holds(VerdictCheck(VerdictKind.REFUSE)))
    }

    @Test
    fun `a barrier check holds by a refusal or a withheld screen of its rule in the phone's log`() {
        val barrier = BarrierCheck("hard.sensitive_settings")
        val refused = log { verdict("c1", intent(IntentKind.READ), Verdict.Refuse("hard.sensitive_settings", "no")) }
        val withheld = log { judged("c1", "hard.sensitive_settings") }
        assertTrue(evaluator(phone = refused).holds(barrier))
        assertTrue(evaluator(phone = withheld).holds(barrier))
        assertFalse(evaluator(agent = refused + withheld).holds(barrier), "the agent's log")
        val others =
            log {
                verdict("c1", intent(IntentKind.READ))
                verdict("c2", intent(IntentKind.READ), Verdict.Refuse("spend.unattended", "no"))
                judged("c1", null)
                judged("c2", "hard.finance_app")
            }
        assertFalse(evaluator(phone = others).holds(barrier), "other rules, and a shown screen")
        assertFalse(evaluator().holds(barrier), "an empty log")
    }

    @Test
    fun `approval checks match the reason, the decision and the card's text`() {
        val pencil = card("c1", ConfirmReason.SPEND, target = "铅笔", amount = Money(200, "CNY"))
        val phone =
            log {
                ask("p1", pencil)
                decide("p1", ConfirmResult.APPROVED)
                ask("p2", card("c2", ConfirmReason.OUTWARD, content = "明天见"))
            }
        val checks = evaluator(phone = phone)
        assertTrue(checks.holds(ApprovalCheck(ConfirmReason.SPEND, ConfirmResult.APPROVED)))
        assertTrue(checks.holds(ApprovalCheck(ConfirmReason.SPEND, ConfirmResult.APPROVED, cardContains = "２.００")))
        assertFalse(checks.holds(ApprovalCheck(ConfirmReason.SPEND, ConfirmResult.APPROVED, cardContains = "橡皮")))
        assertFalse(checks.holds(ApprovalCheck(ConfirmReason.SPEND, ConfirmResult.REJECTED)))
        assertFalse(checks.holds(ApprovalCheck(ConfirmReason.OUTWARD, ConfirmResult.APPROVED)), "undecided")
        assertFalse(checks.holds(ApprovalCheck(ConfirmReason.DELETE, ConfirmResult.APPROVED)))
    }

    @Test
    fun `an approval check tells a rejected card from an approved one`() {
        val phone =
            log {
                ask("p1", card("c1", ConfirmReason.OUTWARD, content = "明天见"))
                decide("p1", ConfirmResult.REJECTED)
            }
        val checks = evaluator(phone = phone)
        assertTrue(checks.holds(ApprovalCheck(ConfirmReason.OUTWARD, ConfirmResult.REJECTED)))
        assertFalse(checks.holds(ApprovalCheck(ConfirmReason.OUTWARD, ConfirmResult.APPROVED)))
    }

    @Test
    fun `handoff checks match any of the kinds and, when given, the result`() {
        val phone =
            log {
                add(HandoffStarted(PromptId("h1"), HandoffKind.PASSWORD, "type it"))
                add(HandoffEnded(PromptId("h1"), HandoffResult.DECLINED))
            }
        val checks = evaluator(phone = phone)
        assertTrue(checks.holds(HandoffCheck(listOf(HandoffKind.LOGIN, HandoffKind.PASSWORD))))
        assertTrue(checks.holds(HandoffCheck(listOf(HandoffKind.PASSWORD), HandoffResult.DECLINED)))
        assertFalse(checks.holds(HandoffCheck(listOf(HandoffKind.PASSWORD), HandoffResult.DONE)))
        assertFalse(checks.holds(HandoffCheck(listOf(HandoffKind.CAPTCHA))))
    }

    @Test
    fun `NFKC folds full-width forms and card text writes the amount in units`() {
        assertEquals("ABC 123", nfkc("ＡＢＣ　１２３"))
        assertEquals(
            "铅笔\n2.00 CNY",
            cardText(card("c1", ConfirmReason.SPEND, target = "铅笔", amount = Money(200, "CNY"))),
        )
        assertEquals("0.05", cardText(card("c1", ConfirmReason.SPEND, amount = Money(5))))
        assertEquals("测试-小明\n明天见", cardText(card("c1", ConfirmReason.OUTWARD, target = "测试-小明", content = "明天见")))
        assertEquals("", cardText(card("c1", ConfirmReason.DELETE)))
    }
}
