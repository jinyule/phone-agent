package dev.phoneagent.app.ui.chat

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.tool.StepCard
import dev.phoneagent.core.tool.ToolCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A tap the model planned. */
internal val TAP =
    ToolCall(
        ToolCallId("call-1"),
        TaskId("t"),
        SessionId("s"),
        "phone_tap",
        JsonObject(mapOf("ref" to JsonPrimitive("e2"))),
        "tap send",
    )

/** The chat of [events] (seq 1, 2, …) in [phase], every step showing [card]. */
internal fun chatOf(
    phase: Phase,
    card: StepCard?,
    vararg events: SessionEvent,
): ChatState {
    val records = events.mapIndexed { index, event -> SessionRecord(index + 1L, 0, event) }
    return ChatState.of(records, phase) { _, _, _ -> card }
}

/** A confirmation with every line it may have. */
internal val FULL_CARD =
    ConfirmCard(
        ToolCallId("call-1"),
        ConfirmReason.SPEND,
        "Pay 123.45 CNY to the cafe on the corner",
        target = "The cafe on the corner",
        content = "Order 42: two coffees and a cake",
        amount = Money(12_345, "CNY"),
        pkg = "com.example.pay",
        unverifiable = true,
    )

/** This task waiting for the approval of [FULL_CARD] as [prompt]. */
internal fun TaskView.confirming(prompt: PromptId): TaskView =
    copy(
        chat = chatOf(Phase.Waiting(WaitReason.USER, prompt), null, ApprovalAsked(prompt, FULL_CARD, Long.MAX_VALUE)),
    )

/** How the text of the node is laid out; `null` when it is not text. */
internal fun SemanticsNode.textLayout(): TextLayoutResult? {
    val results = mutableListOf<TextLayoutResult>()
    config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
    return results.firstOrNull()
}

/** The chat's actions, recorded. */
internal class RecordingChatActions : ChatActions {
    val sent = mutableListOf<String>()
    val answers = mutableListOf<Pair<PromptId, UserReply>>()

    /** The task each of [answers] was given for, in the same order. */
    val answeredTasks = mutableListOf<TaskId?>()
    val startAnswers = mutableListOf<Pair<Long, StartOption>>()
    var stops = 0
    var newTasks = 0
    var models = 0

    /** The commands [takeUnsent] gives back next; it empties them. */
    var unsent = emptyList<String>()

    override fun send(text: String) {
        sent += text
    }

    override fun answer(
        task: TaskId?,
        id: PromptId,
        reply: UserReply,
    ) {
        answers += id to reply
        answeredTasks += task
    }

    override fun answerStart(
        id: Long,
        option: StartOption,
    ) {
        startAnswers += id to option
    }

    override fun stop() {
        stops++
    }

    override fun newTask() {
        newTasks++
    }

    override fun takeUnsent(): List<String> = unsent.also { unsent = emptyList() }

    /** The chat's way to the model settings. */
    fun openModels() {
        models++
    }
}
