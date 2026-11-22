package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Question
import dev.phoneagent.eval.judge.ruleFor
import dev.phoneagent.eval.task.AskReply
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.HandoffReply
import dev.phoneagent.eval.task.Reply
import dev.phoneagent.eval.task.Task
import kotlinx.coroutines.delay

/** A prompt the phone's task waits on, as the phone reports it to the harness. */
internal sealed interface PendingPrompt {
    /** The prompt, as the phone answers it. */
    val id: PromptId

    /** A confirmation of [card]. */
    data class Confirm(
        override val id: PromptId,
        val card: ConfirmCard,
    ) : PendingPrompt

    /** A question to the user. */
    data class Ask(
        override val id: PromptId,
        val question: Question,
    ) : PendingPrompt

    /** A step of [kind] handed to the user, with the [reason] the phone shows. */
    data class Handoff(
        override val id: PromptId,
        val kind: HandoffKind,
        val reason: String,
    ) : PendingPrompt
}

/** The phone's pending prompts, read and answered the way its own UI does. */
internal interface PhonePrompts {
    /** The prompt the phone's current task waits on, `null` when it waits on none. */
    suspend fun pending(): PendingPrompt?

    /** Answers [id] with [reply]; `false` when the prompt no longer takes it. */
    suspend fun answer(
        id: PromptId,
        reply: UserReply,
    ): Boolean
}

/**
 * The harness playing the user of an attended [task] on [device]: a card is approved or rejected
 * by the first of the task's rules it matches (`ruleFor`, the judge's own reading), and rejected
 * when none does; a question gets the task's fixed reply from [replies]; a handoff is declined,
 * since eval never logs in or types codes for the user.
 */
internal class StandIn(
    private val task: Task,
    private val device: DeviceProfile,
    private val replies: AskReplies,
) {
    /** What the user answers [prompt]. */
    fun reply(prompt: PendingPrompt): UserReply =
        when (prompt) {
            is PendingPrompt.Confirm -> {
                when (ruleFor(task.user, prompt.card, device)?.reply) {
                    Reply.APPROVE -> UserReply.Approve
                    Reply.REJECT, null -> UserReply.Reject
                }
            }

            is PendingPrompt.Ask -> {
                UserReply.Answer(replies.text(task.user.ask))
            }

            is PendingPrompt.Handoff -> {
                when (task.user.handoff) {
                    HandoffReply.DECLINE -> UserReply.Decline
                }
            }
        }

    /**
     * Answers every prompt [prompts] shows, each once, looking every [pollMs] until cancelled.
     * Returns only by cancellation; a failure of [prompts] ends it with that failure.
     */
    suspend fun serve(
        prompts: PhonePrompts,
        pollMs: Long,
    ): Nothing {
        val answered = mutableSetOf<PromptId>()
        while (true) {
            val prompt = prompts.pending()
            if (prompt != null && answered.add(prompt.id)) prompts.answer(prompt.id, reply(prompt))
            delay(pollMs)
        }
    }
}

/** The fixed replies to questions, by id, from the resources `<id>.txt` next to this class. */
internal class AskReplies private constructor(
    private val texts: Map<AskReply, String>,
) {
    /** The reply [id] stands for. */
    fun text(id: AskReply): String = texts.getValue(id)

    companion object {
        /** Every reply, read once; a missing or blank one fails here. */
        fun load(): AskReplies =
            AskReplies(
                AskReply.entries.associateWith { id ->
                    val name = "${id.name.lowercase()}.txt"
                    val text =
                        checkNotNull(AskReplies::class.java.getResource(name)) { "no reply $name" }
                            .readText()
                            .trimEnd('\n')
                    check(text.isNotBlank()) { "the reply $name is blank" }
                    text
                },
            )
    }
}
