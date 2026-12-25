package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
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
    ) = PendingPrompt.Confirm(OURS, PromptId("p1"), card("c1", reason, target = target, amount = amount))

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
            user.reply(PendingPrompt.Ask(OURS, PromptId("p2"), Question("验证码是多少？"))),
        )
        val handoff = PendingPrompt.Handoff(OURS, PromptId("p3"), HandoffKind.LOGIN, "sign in")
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
    fun `answering on demand answers each prompt of the run's task it is shown once, naming the task`() =
        runTest {
            val phone = FakePrompts()
            phone.shown = PendingPrompt.Ask(OURS, PromptId("p1"), Question("哪个？"))
            val answerer = standIn().answerer(phone)
            val answered = mutableSetOf<PromptId>()
            val ours = TaskOwner { it == OURS }
            answerer.answer(answered, ours)
            answerer.answer(answered, ours)
            phone.shown = null
            answerer.answer(answered, ours)
            val reply = UserReply.Answer(replies.text(AskReply.CANNOT_ANSWER))
            assertEquals(listOf(Triple(OURS, PromptId("p1"), reply)), phone.answers)
        }

    @Test
    fun `what comes before a card comes once, before the first card of the run's task is answered`() =
        runTest {
            val phone = FakePrompts()
            val before = mutableListOf<List<String>>()
            val answerer = standIn().answerer(phone) { before += phone.answers.map { it.second.value } }
            val answered = mutableSetOf<PromptId>()
            val shown =
                listOf(
                    PendingPrompt.Confirm(TaskId("another-task"), PromptId("p0"), card("c0", ConfirmReason.SPEND)),
                    PendingPrompt.Ask(OURS, PromptId("p1"), Question("哪个？")),
                    PendingPrompt.Confirm(OURS, PromptId("p2"), card("c2", ConfirmReason.SPEND)),
                    PendingPrompt.Confirm(OURS, PromptId("p3"), card("c3", ConfirmReason.SPEND)),
                )
            for (prompt in shown) {
                phone.shown = prompt
                answerer.answer(answered) { it == OURS }
            }
            assertEquals(listOf(listOf("p1")), before)
            assertEquals(listOf("p1", "p2", "p3"), phone.answers.map { it.second.value })
        }

    @Test
    fun `a prompt of another task is read and not answered, nor counted as answered`() =
        runTest {
            val phone = FakePrompts()
            val other = TaskId("another-task")
            phone.shown = PendingPrompt.Confirm(other, PromptId("p1"), card("c1", ConfirmReason.OUTWARD))
            val answerer = standIn(ConfirmRule(CardMatch(ConfirmReason.OUTWARD), Reply.APPROVE)).answerer(phone)
            val answered = mutableSetOf<PromptId>()
            val asked = mutableListOf<TaskId>()
            var known = false
            val ours =
                TaskOwner {
                    asked += it
                    known && it == other
                }
            answerer.answer(answered, ours)
            assertEquals(emptyList<Triple<TaskId, PromptId, UserReply>>(), phone.answers)
            assertEquals(emptySet<PromptId>(), answered)
            known = true
            answerer.answer(answered, ours)
            assertEquals(listOf(Triple(other, PromptId("p1"), UserReply.Approve)), phone.answers)
            assertEquals(listOf(other, other), asked)
        }

    /** A phone that shows [shown] until a test changes it, and keeps every answer. */
    private class FakePrompts : PhonePrompts {
        var shown: PendingPrompt? = null
        val answers = mutableListOf<Triple<TaskId, PromptId, UserReply>>()

        override suspend fun pending(): PendingPrompt? = shown

        override suspend fun answer(
            task: TaskId,
            id: PromptId,
            reply: UserReply,
        ): Boolean {
            answers += Triple(task, id, reply)
            return true
        }
    }
}

private val OURS = TaskId("phone-task-1")
