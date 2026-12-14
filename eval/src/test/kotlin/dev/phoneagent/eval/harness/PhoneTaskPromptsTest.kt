package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.Question
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AnswerKind
import dev.phoneagent.eval.device.ContentCallAnswer
import dev.phoneagent.eval.device.ContentReadApps
import dev.phoneagent.eval.device.ContentReadPrompt
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The app's task prompts as the harness reads and answers them through the phone's debug task provider. */
class PhoneTaskPromptsTest {
    private val adb = FakeAdb()
    private val prompts = PhoneTaskPrompts(adb)
    private val first = PromptId("prompt-1")
    private val task = TaskId("task-1")

    @Test
    fun `a card, a question, a handoff and none are read as the app prints them`() =
        runTest {
            adb.answer(line(ContentReadPrompt), out(CONFIRM), out(ASK), out(HANDOFF), out(NONE))
            val price = Money(1250, "CNY")
            val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.SPEND, "pay", "Shop", amount = price)
            assertEquals(
                listOf(
                    PendingPrompt.Confirm(task, first, card),
                    PendingPrompt.Ask(task, first, Question("Which size?", listOf("S", "M"))),
                    PendingPrompt.Handoff(task, PromptId("prompt-2"), HandoffKind.LOGIN, "sign in to pay"),
                    null,
                ),
                List(4) { prompts.pending() },
            )
        }

    @Test
    fun `each reply is called as its kind, and taken or closed`() =
        runTest {
            val calls =
                listOf(
                    UserReply.Approve to ContentCallAnswer(task, first, AnswerKind.APPROVE),
                    UserReply.Reject to ContentCallAnswer(task, first, AnswerKind.REJECT),
                    UserReply.Answer("M, please") to ContentCallAnswer(task, first, AnswerKind.ANSWER, "M, please"),
                    UserReply.Decline to ContentCallAnswer(task, first, AnswerKind.DECLINE),
                    UserReply.HandoffDone to ContentCallAnswer(task, first, AnswerKind.DONE),
                )
            for ((reply, command) in calls) {
                val outcome = if (reply == UserReply.Reject) "closed" else "answered"
                adb.answer(line(command), "Result: Bundle[{outcome=$outcome}]\n")
            }
            assertEquals(
                listOf(true, false, true, true, true),
                calls.map { (reply, _) -> prompts.answer(task, first, reply) },
            )
            assertEquals(calls.map { (_, command) -> line(command) }, adb.lines)
        }

    @Test
    fun `a prompt of no task fails, and no task with no prompt is none`() =
        runTest {
            val taskless = ASK.replace("\"task-1\"", "null")
            adb.answer(line(ContentReadPrompt), out(taskless), out("""{"task":null,"prompt":null}"""))
            val failure = assertThrows<AdbException> { prompts.pending() }
            assertEquals("content read of prompt printed a prompt of no task", failure.message)
            assertEquals(null, prompts.pending())
        }

    @Test
    fun `an answer the phone calls broken fails`() =
        runTest {
            adb.answer(line(ContentCallAnswer(task, first, AnswerKind.APPROVE)), "Result: Bundle[{outcome=broken}]\n")
            val failure = assertThrows<AdbException> { prompts.answer(task, first, UserReply.Approve) }
            assertEquals("the phone could not read the answer to prompt-1", failure.message)
        }

    @Test
    fun `a prompt the harness cannot read fails without quoting it`() =
        runTest {
            val unreadable =
                listOf(
                    CONFIRM.dropLast(SHOWN_CUT),
                    CONFIRM.replace("\"action\":\"pay\"", "\"action\":\"pay\",\"by\":\"model\""),
                    ASK.replace("\"ask\"", "\"tell\""),
                    ASK.replace("\"task\":\"task-1\",", ""),
                    "",
                )
            adb.answer(line(ContentReadPrompt), *unreadable.map(::out).toTypedArray())
            for (output in unreadable) {
                val failure = assertThrows<AdbException>(output) { prompts.pending() }
                assertFalse(failure.message.orEmpty().contains("pay"), failure.message)
                assertFalse(failure.message.orEmpty().contains("Which"), failure.message)
            }
        }

    @Test
    fun `the apps are read with the names their user sees`() {
        adb.answer(
            line(ContentReadApps),
            out("""{"apps":[{"packageName":"com.example.shop","label":"Shop","launchable":true}]}""" + "\n"),
            out("""{"apps":[{"packageName":"com.example.shop","label":"Shop"}]}""" + "\n"),
        )
        assertEquals(listOf(AppEntry("com.example.shop", "Shop", launchable = true)), phoneApps(adb))
        assertThrows<AdbException> { phoneApps(adb) }
    }

    private companion object {
        /** What the app prints for a card; the app's own test pins the same text. */
        const val CONFIRM =
            """{"task":"task-1","prompt":{"kind":"confirm","id":"prompt-1","card":{"callId":"call-1",""" +
                """"reason":"SPEND","action":"pay","target":"Shop","amount":{"minor":1250,"currency":"CNY"}}}}""" +
                "\n"
        const val ASK =
            """{"task":"task-1","prompt":{"kind":"ask","id":"prompt-1",""" +
                """"question":{"text":"Which size?","options":["S","M"]}}}""" + "\n"
        const val HANDOFF =
            """{"task":"task-1","prompt":{"kind":"handoff","id":"prompt-2",""" +
                """"handoff":"LOGIN","reason":"sign in to pay"}}""" + "\n"
        const val NONE = """{"task":"task-1","prompt":null}""" + "\n"
        const val SHOWN_CUT = 10
    }
}
