package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.Question
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.QuestionAsked
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The card's cool-down phase1 §6 asks for, written here rather than read from the code under test. */
private const val ARMING_SPEC_MS = 400L

/** How far either side of [ARMING_SPEC_MS] the card is looked at: less than a 50 ms change of it. */
private const val EDGE_MS = 30L

/**
 * The prompts the task waits for: a confirmation, a question, a hand-off, and their answers; a
 * hand-off of a task on the main display says what "done" does there. Taps on a confirmation card
 * in its first moments are ignored, anew for each card.
 */
@RunWith(AndroidJUnit4::class)
class ChatPromptsTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prompt = PromptId("prompt-1")
    private val task = TaskId("task-a")
    private val actions = RecordingChatActions()

    private fun text(id: Int): String = context.getString(id)

    private fun show(view: TaskView) {
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
    }

    @Test
    fun aConfirmationIsAllowedOrNot() {
        val card =
            ConfirmCard(
                ToolCallId("call-1"),
                ConfirmReason.SPEND,
                "pay",
                target = "Cafe",
                amount = Money(12_345, "CNY"),
            )
        show(
            TaskView(
                chatOf(
                    Phase.Waiting(WaitReason.USER, prompt),
                    null,
                    ApprovalAsked(prompt, card, expiresAt = Long.MAX_VALUE),
                ),
                task = task,
            ),
        )

        compose.onNodeWithText(text(R.string.confirm_spend)).assertExists()
        compose
            .onNodeWithText(
                context.getString(R.string.detail_line, text(R.string.detail_target), "Cafe"),
            ).assertExists()
        compose
            .onNodeWithText(
                context.getString(R.string.detail_line, text(R.string.detail_amount), "CNY 123.45"),
            ).assertExists()
        // Armed only once it has shown for a while (the next test).
        compose.mainClock.advanceTimeBy(ARMING_SPEC_MS + EDGE_MS)
        compose.onNodeWithText(text(R.string.confirm_approve)).performClick()
        compose.onNodeWithText(text(R.string.confirm_reject)).performClick()
        assertEquals(listOf(prompt to UserReply.Approve, prompt to UserReply.Reject), actions.answers)
        assertEquals("answered as the shown task's", listOf(task, task), actions.answeredTasks)
    }

    @Test
    fun aQuestionIsAnsweredByAnOptionTheComposerOrSkipped() {
        val asked = QuestionAsked(prompt, ToolCallId("call-1"), Question("how many?", listOf("two", "four")))
        show(TaskView(chatOf(Phase.Waiting(WaitReason.USER, prompt), null, asked), task = task))

        compose.onNodeWithText("how many?").assertExists()
        compose.onNodeWithText("four").performClick()
        compose.onNodeWithText(text(R.string.ask_skip)).performClick()
        compose.onNodeWithText(text(R.string.chat_answer_hint)).assertExists()
        assertEquals(listOf(prompt to UserReply.Answer("four"), prompt to UserReply.Decline), actions.answers)
        assertEquals(listOf(task, task), actions.answeredTasks)
    }

    @Test
    fun aHandOffIsDoneOrGivenBack() {
        show(
            TaskView(
                chatOf(
                    Phase.Waiting(WaitReason.HANDOFF, prompt),
                    null,
                    HandoffStarted(prompt, HandoffKind.PAYMENT, "pay the bill"),
                ),
                task = task,
            ),
        )
        compose.onNodeWithText(text(R.string.handoff_kind_payment)).assertExists()
        compose.onNodeWithText("pay the bill").assertExists()
        compose.onNodeWithText(text(R.string.handoff_did_it)).performClick()
        compose.onNodeWithText(text(R.string.handoff_give_back)).performClick()
        assertEquals(listOf(prompt to UserReply.HandoffDone, prompt to UserReply.Decline), actions.answers)
        assertEquals(listOf(task, task), actions.answeredTasks)
    }

    @Test
    fun aHandOffOfATaskOnTheMainDisplaySaysDoneMovesTheAppToTheBackAndOneElsewhereDoesNot() {
        val waiting =
            chatOf(
                Phase.Waiting(WaitReason.HANDOFF, prompt),
                null,
                HandoffStarted(prompt, HandoffKind.LOGIN, "sign in"),
            )
        var view by mutableStateOf(TaskView(waiting, mainDisplay = SurfacePlan.Main(reason = null)))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val note = context.getString(R.string.handoff_main_returns, text(R.string.handoff_did_it))

        compose.onNodeWithText(note).assertExists()
        view = view.copy(mainDisplay = null)
        compose.waitForIdle()
        compose.onNodeWithText("sign in").assertExists()
        compose.onNodeWithText(note).assertDoesNotExist()
    }

    @Test
    fun aConfirmationCardIsDisabledForItsFirst400MsAnewForEachTaskAndPrompt() {
        compose.mainClock.autoAdvance = false
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note")
        val second = PromptId("prompt-2")

        fun waitingFor(
            id: PromptId,
            of: TaskId,
        ) = TaskView(
            chatOf(Phase.Waiting(WaitReason.USER, id), null, ApprovalAsked(id, card, expiresAt = Long.MAX_VALUE)),
            task = of,
        )
        var view by mutableStateOf(waitingFor(prompt, task))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val allow = compose.onNodeWithText(text(R.string.confirm_approve))
        val reject = compose.onNodeWithText(text(R.string.confirm_reject))

        compose.mainClock.advanceTimeBy(ARMING_SPEC_MS - EDGE_MS)
        allow.assertIsNotEnabled()
        reject.assertIsNotEnabled().performClick()
        assertEquals("tapped before the card was armed", emptyList<Any>(), actions.answers)
        compose.mainClock.advanceTimeBy(2 * EDGE_MS)
        allow.assertIsEnabled().performClick()
        assertEquals(listOf(prompt to UserReply.Approve), actions.answers)

        // The card shown again, for the call's next approval: its first moments count anew.
        view = waitingFor(second, task)
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        allow.assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(ARMING_SPEC_MS + EDGE_MS)
        allow.assertIsEnabled()

        // Another task's card of the same prompt id: anew too.
        view = waitingFor(second, TaskId("task-b"))
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        allow.assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(ARMING_SPEC_MS + EDGE_MS)
        allow.assertIsEnabled()
    }

    @Test
    fun aTouchThatBeganWhileTheCardWasDisabledIsNoTap() {
        compose.mainClock.autoAdvance = false
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note")
        show(
            TaskView(
                chatOf(
                    Phase.Waiting(WaitReason.USER, prompt),
                    null,
                    ApprovalAsked(prompt, card, expiresAt = Long.MAX_VALUE),
                ),
                task = task,
            ),
        )
        val allow = compose.onNodeWithText(text(R.string.confirm_approve))

        compose.mainClock.advanceTimeByFrame()
        allow.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(ARMING_SPEC_MS + EDGE_MS)
        allow.assertIsEnabled().performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(emptyList<Any>(), actions.answers)
    }
}
