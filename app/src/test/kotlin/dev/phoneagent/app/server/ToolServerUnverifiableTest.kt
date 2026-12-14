package dev.phoneagent.app.server

import dev.phoneagent.app.R
import dev.phoneagent.app.server.ToolServerService.Shown
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The notification of a task the computer opened (a computer's task, or one it started to run)
 * says, as the phone's own task's does, when the card it waits on is one whose send cannot be
 * checked (`ConfirmCard.unverifiable`), and only then.
 */
class ToolServerUnverifiableTest {
    private val listening = ServerState.Listening(PORT, paused = false)
    private val task = TaskId("test-run")
    private val asked = PromptId("prompt-1")
    private val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.OUTWARD, "send")

    /** A task opened by [origin], waiting for the answer to [waitedOn] with [card] also pending. */
    private fun waiting(
        origin: TaskOrigin,
        waitedOn: ConfirmCard,
        other: ConfirmCard? = null,
    ): TaskView {
        val prompts =
            listOfNotNull(
                PendingPrompt.Confirm(asked, waitedOn),
                other?.let { PendingPrompt.Confirm(PromptId("prompt-2"), it) },
            ).associateBy { it.id }
        val chat = ChatState(prompts = prompts, phase = Phase.Waiting(WaitReason.USER, asked))
        return TaskView(chat = chat, origin = origin, task = task, working = true)
    }

    @Test
    fun aComputersTaskWaitingOnACardThatCannotBeCheckedSaysSo() {
        val unverifiable = card.copy(unverifiable = true)
        assertEquals(
            Shown(R.string.task_waiting_unverifiable, pause = true),
            Shown.of(listening, waiting(TaskOrigin.COMPUTER, unverifiable)),
        )
        assertEquals(
            Shown(R.string.task_waiting_user, pause = true),
            Shown.of(listening, waiting(TaskOrigin.COMPUTER, card, other = unverifiable)),
        )
    }

    @Test
    fun aTaskTheComputerStartedWaitingOnACardThatCannotBeCheckedSaysSo() {
        val unverifiable = card.copy(unverifiable = true)
        assertEquals(
            Shown(R.string.task_waiting_unverifiable, stop = task),
            Shown.of(listening, waiting(TaskOrigin.RUN, unverifiable)),
        )
        assertEquals(
            Shown(R.string.task_waiting_user, stop = task),
            Shown.of(listening, waiting(TaskOrigin.RUN, card, other = unverifiable)),
        )
    }
}

private const val PORT = 29_472
