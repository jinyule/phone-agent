package dev.phoneagent.app.debug

import android.content.Context
import dev.phoneagent.app.adapters.screen.AndroidAppCatalog
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Question
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/**
 * What the shell reads and answers of the app's task through [DebugTaskProvider]: the prompt the
 * task waits on, the answer to it, and the installed apps. Every read and answer of the task is
 * made on the main thread, where the process's [dev.phoneagent.app.task.TaskController] lives.
 */
internal object DebugTasks {
    /** The current task and the prompt it waits on now, read together, as a [PromptReport]. */
    fun prompt(context: Context): String {
        val report =
            onMain {
                val view = Tasks.of(context).view.value
                PromptReport(view.task, view.chat?.waitingFor?.let(ShownPrompt::of))
            }
        return WIRE.encodeToString(serializer<PromptReport>(), report)
    }

    /**
     * Answers the prompt [request] names through `TaskController.answer`, the entry the chat's
     * buttons use, with no judgement of its own; [request] is an [AnswerRequest] in JSON. The task it
     * names must be the current one when the controller takes the answer, checked on the main thread
     * in the same step: a prompt of another task with the same id is closed.
     */
    fun answer(
        context: Context,
        request: String?,
    ): AnswerOutcome {
        val (answer, reply) =
            AnswerRequest.decode(request)?.let { decoded -> decoded.userReply()?.let { decoded to it } }
                ?: return AnswerOutcome.BROKEN
        val taken = onMain { Tasks.of(context).answer(answer.task, answer.id, reply) }
        return if (taken) AnswerOutcome.ANSWERED else AnswerOutcome.CLOSED
    }

    /** The apps the task's tools see (`AppCatalog.apps`), as an [AppsReport]. */
    fun apps(context: Context): String {
        val apps = runBlocking { AndroidAppCatalog(context).apps() }
        return WIRE.encodeToString(serializer<AppsReport>(), AppsReport(apps))
    }

    private fun <T> onMain(block: () -> T): T = runBlocking(Dispatchers.Main.immediate) { block() }
}

/**
 * `{"task":…,"prompt":…}`: the current task, `null` without one, and the prompt it waits on, `null`
 * when it waits on none. Prompt ids count anew in each task, so an answer names both.
 */
@Serializable
internal data class PromptReport(
    val task: TaskId?,
    val prompt: ShownPrompt?,
)

/** A prompt as the shell reads it; `kind` says which. Card and question are encoded as the session log has them. */
@Serializable
internal sealed interface ShownPrompt {
    /** The prompt, as an answer names it. */
    val id: PromptId

    /** `"kind":"confirm"`: approve or reject [card]. */
    @Serializable
    @SerialName("confirm")
    data class Confirm(
        override val id: PromptId,
        val card: ConfirmCard,
    ) : ShownPrompt

    /** `"kind":"ask"`: answer [question]. */
    @Serializable
    @SerialName("ask")
    data class Ask(
        override val id: PromptId,
        val question: Question,
    ) : ShownPrompt

    /** `"kind":"handoff"`: do a step of [handoff] yourself, for [reason]. */
    @Serializable
    @SerialName("handoff")
    data class Handoff(
        override val id: PromptId,
        val handoff: HandoffKind,
        val reason: String,
    ) : ShownPrompt

    companion object {
        /** [prompt] as the shell reads it. */
        fun of(prompt: PendingPrompt): ShownPrompt =
            when (prompt) {
                is PendingPrompt.Confirm -> Confirm(prompt.id, prompt.card)
                is PendingPrompt.Ask -> Ask(prompt.id, prompt.question)
                is PendingPrompt.Handoff -> Handoff(prompt.id, prompt.kind, prompt.reason)
            }
    }
}

/** `{"apps":[…]}`: every installed app, as `AppCatalog.apps` lists them. */
@Serializable
internal data class AppsReport(
    val apps: List<AppEntry>,
)

/**
 * An answer from the shell: `{"task":…,"id":…,"reply":"approve"|"reject"|"answer"|"decline"|"done"}`,
 * and `"text"` (non-blank) with `answer` only; [task] and [id] are what the prompt report gave.
 * Anything else is broken and answers nothing.
 */
@Serializable
internal data class AnswerRequest(
    val task: TaskId,
    val id: PromptId,
    val reply: ReplyKind,
    val text: String? = null,
) {
    /** The reply this asks for, or `null` when [text] does not go with [reply]. */
    fun userReply(): UserReply? =
        when (reply) {
            ReplyKind.ANSWER -> text?.takeIf { it.isNotBlank() }?.let(UserReply::Answer)
            ReplyKind.APPROVE -> UserReply.Approve.takeIf { text == null }
            ReplyKind.REJECT -> UserReply.Reject.takeIf { text == null }
            ReplyKind.DECLINE -> UserReply.Decline.takeIf { text == null }
            ReplyKind.DONE -> UserReply.HandoffDone.takeIf { text == null }
        }

    companion object {
        /** [request] decoded, or `null` when it is missing, too long or not an answer request. */
        fun decode(request: String?): AnswerRequest? {
            if (request == null || request.length > MAX_REQUEST_CHARS) return null
            return try {
                WIRE.decodeFromString(serializer<AnswerRequest>(), request)
            } catch (ignoredBroken: IllegalArgumentException) {
                // Not JSON, not this shape, or a blank id: the outcome says broken.
                null
            }
        }

        /** The longest answer request taken, in chars. */
        const val MAX_REQUEST_CHARS: Int = 8 * 1024
    }
}

/** The reply an [AnswerRequest] asks for. */
@Serializable
internal enum class ReplyKind {
    @SerialName("approve")
    APPROVE,

    @SerialName("reject")
    REJECT,

    @SerialName("answer")
    ANSWER,

    @SerialName("decline")
    DECLINE,

    @SerialName("done")
    DONE,
}

/** How an answer went, as `content call` prints it (`outcome=<wire>`). */
internal enum class AnswerOutcome(
    val wire: String,
) {
    /** The task took the reply. */
    ANSWERED("answered"),

    /** The prompt takes no reply now (answered, expired or withdrawn), or there is no task. */
    CLOSED("closed"),

    /** The request was not an [AnswerRequest]; nothing was answered. */
    BROKEN("broken"),
}

private val WIRE = Json { classDiscriminator = "kind" }
