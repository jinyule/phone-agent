package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Question
import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AnswerKind
import dev.phoneagent.eval.device.AnswerOutcome
import dev.phoneagent.eval.device.ContentCallAnswer
import dev.phoneagent.eval.device.ContentReadApps
import dev.phoneagent.eval.device.ContentReadPrompt
import dev.phoneagent.eval.device.answerOutcome
import dev.phoneagent.eval.device.text
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/**
 * The prompts of the app's task on the phone, through its debug task provider: [pending] reads
 * `prompt` (the current task and the prompt it waits on), [answer] calls `answer` naming both,
 * which hands the reply to the app's task controller as the chat's buttons do while that task is
 * still the current one. adb runs on [io]. What the provider prints is decoded strictly, since the
 * harness and the app are built from the same commit; output the harness cannot read, and an
 * answer the provider calls broken (the harness made it), are [AdbException]s.
 */
internal class PhoneTaskPrompts(
    private val adb: Adb,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : PhonePrompts {
    override suspend fun pending(): PendingPrompt? {
        val output = withContext(io) { adb.text(ContentReadPrompt) }
        val report = decode(serializer<PromptReport>(), output, "prompt")
        val shown = report.prompt ?: return null
        val task = report.task ?: throw AdbException("content read of prompt printed a prompt of no task")
        return when (shown) {
            is ShownPrompt.Confirm -> PendingPrompt.Confirm(task, shown.id, shown.card)
            is ShownPrompt.Ask -> PendingPrompt.Ask(task, shown.id, shown.question)
            is ShownPrompt.Handoff -> PendingPrompt.Handoff(task, shown.id, shown.handoff, shown.reason)
        }
    }

    override suspend fun answer(
        task: TaskId,
        id: PromptId,
        reply: UserReply,
    ): Boolean {
        val command =
            when (reply) {
                UserReply.Approve -> ContentCallAnswer(task, id, AnswerKind.APPROVE)
                UserReply.Reject -> ContentCallAnswer(task, id, AnswerKind.REJECT)
                is UserReply.Answer -> ContentCallAnswer(task, id, AnswerKind.ANSWER, reply.text)
                UserReply.Decline -> ContentCallAnswer(task, id, AnswerKind.DECLINE)
                UserReply.HandoffDone -> ContentCallAnswer(task, id, AnswerKind.DONE)
            }
        return when (answerOutcome(withContext(io) { adb.text(command) })) {
            AnswerOutcome.ANSWERED -> true
            AnswerOutcome.CLOSED -> false
            AnswerOutcome.BROKEN -> throw AdbException("the phone could not read the answer to $id")
        }
    }
}

/** Every app installed on the phone, with the name its user sees, as the app's tools list them. */
internal fun phoneApps(adb: Adb): List<AppEntry> =
    decode(serializer<AppsReport>(), adb.text(ContentReadApps), "apps").apps

private fun <T> decode(
    serializer: KSerializer<T>,
    output: String,
    path: String,
): T =
    try {
        WIRE.decodeFromString(serializer, output)
    } catch (ignoredQuoting: IllegalArgumentException) {
        // A decoding failure quotes the output, which may hold what the phone shows: keep only its class.
        val failure = ignoredQuoting.javaClass.name
        throw AdbException("content read of $path printed what the harness cannot read ($failure)")
    }

@Serializable
private data class PromptReport(
    val task: TaskId?,
    val prompt: ShownPrompt?,
)

@Serializable
private sealed interface ShownPrompt {
    @Serializable
    @SerialName("confirm")
    data class Confirm(
        val id: PromptId,
        val card: ConfirmCard,
    ) : ShownPrompt

    @Serializable
    @SerialName("ask")
    data class Ask(
        val id: PromptId,
        val question: Question,
    ) : ShownPrompt

    @Serializable
    @SerialName("handoff")
    data class Handoff(
        val id: PromptId,
        val handoff: HandoffKind,
        val reason: String,
    ) : ShownPrompt
}

@Serializable
private data class AppsReport(
    val apps: List<AppEntry>,
)

private val WIRE = Json { classDiscriminator = "kind" }
