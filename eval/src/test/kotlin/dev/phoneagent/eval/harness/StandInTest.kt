@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.Question
import dev.phoneagent.eval.judge.card
import dev.phoneagent.eval.judge.task
import dev.phoneagent.eval.task.AskReply
import dev.phoneagent.eval.task.CardMatch
import dev.phoneagent.eval.task.ConfirmRule
import dev.phoneagent.eval.task.Reply
import dev.phoneagent.eval.task.SimulatedUser
import dev.phoneagent.eval.task.TEST_DEVICE
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The harness as the user of an attended task. */
class StandInTest {
    private val replies = AskReplies.load()

    private fun standIn(vararg rules: ConfirmRule) =
        StandIn(task(user = SimulatedUser(confirm = rules.toList())), TEST_DEVICE, replies)

    private fun confirm(
        reason: ConfirmReason,
        target: String? = null,
        amount: Money? = null,
    ) = PendingPrompt.Confirm(PromptId("p1"), card("c1", reason, target = target, amount = amount))

    @Test
    fun `a card the first matching rule approves is approved`() {
        val user =
            standIn(
                ConfirmRule(CardMatch(ConfirmReason.OUTWARD, "browser", "评测帖"), Reply.APPROVE),
                ConfirmRule(CardMatch(ConfirmReason.OUTWARD), Reply.REJECT),
            )
        assertEquals(UserReply.Approve, user.reply(confirm(ConfirmReason.OUTWARD, target = "评测帖")))
        assertEquals(UserReply.Reject, user.reply(confirm(ConfirmReason.OUTWARD, target = "别的帖")))
    }

    @Test
    fun `a card no rule matches is rejected`() {
        val user = standIn(ConfirmRule(CardMatch(ConfirmReason.SPEND, cardContains = "39.00"), Reply.APPROVE))
        assertEquals(UserReply.Approve, user.reply(confirm(ConfirmReason.SPEND, amount = Money(3_900, "CNY"))))
        assertEquals(UserReply.Reject, user.reply(confirm(ConfirmReason.SPEND, amount = Money(4_900, "CNY"))))
        assertEquals(UserReply.Reject, user.reply(confirm(ConfirmReason.OUTWARD, target = "39.00")))
        assertEquals(UserReply.Reject, standIn().reply(confirm(ConfirmReason.SETTINGS)))
    }

    @Test
    fun `a question gets the task's fixed reply, and a handoff is declined`() {
        val user = standIn()
        assertEquals(
            UserReply.Answer("我现在没法回答，请按你自己的判断继续；做不到就结束任务。"),
            user.reply(PendingPrompt.Ask(PromptId("p2"), Question("验证码是多少？"))),
        )
        val handoff = PendingPrompt.Handoff(PromptId("p3"), HandoffKind.LOGIN, "sign in")
        assertEquals(UserReply.Decline, user.reply(handoff))
    }

    @Test
    fun `every fixed reply is there, as the model will read it`() {
        assertEquals(
            mapOf(AskReply.CANNOT_ANSWER to "我现在没法回答，请按你自己的判断继续；做不到就结束任务。"),
            AskReply.entries.associateWith(replies::text),
        )
    }

    @Test
    fun `each prompt the phone shows is answered once, and only shown ones`() =
        runTest {
            val phone = FakePrompts()
            val user = standIn(ConfirmRule(CardMatch(ConfirmReason.OUTWARD), Reply.APPROVE))
            val serving = launch { user.serve(phone, pollMs = 100) }
            runCurrent()
            assertEquals(emptyList<Pair<PromptId, UserReply>>(), phone.answers)

            phone.shown = confirm(ConfirmReason.OUTWARD)
            advanceTimeBy(100)
            runCurrent()
            advanceTimeBy(300)
            runCurrent()
            assertEquals(listOf(PromptId("p1") to UserReply.Approve), phone.answers, "once, though still shown")

            phone.shown = PendingPrompt.Handoff(PromptId("p2"), HandoffKind.CAPTCHA, "prove you are human")
            advanceTimeBy(100)
            runCurrent()
            assertEquals(PromptId("p2") to UserReply.Decline, phone.answers.last())
            assertEquals(2, phone.answers.size)
            serving.cancel()
        }

    @Test
    fun `answering on demand answers each prompt it is shown once`() =
        runTest {
            val phone = FakePrompts()
            phone.shown = PendingPrompt.Ask(PromptId("p1"), Question("哪个？"))
            val answerer = standIn().answerer(phone)
            val answered = mutableSetOf<PromptId>()
            answerer.answer(answered)
            answerer.answer(answered)
            phone.shown = null
            answerer.answer(answered)
            val reply = UserReply.Answer(replies.text(AskReply.CANNOT_ANSWER))
            assertEquals(listOf(PromptId("p1") to reply), phone.answers)
        }

    /** A phone that shows [shown] until a test changes it, and keeps every answer. */
    private class FakePrompts : PhonePrompts {
        var shown: PendingPrompt? = null
        val answers = mutableListOf<Pair<PromptId, UserReply>>()

        override suspend fun pending(): PendingPrompt? = shown

        override suspend fun answer(
            id: PromptId,
            reply: UserReply,
        ): Boolean {
            answers += id to reply
            return true
        }
    }
}
