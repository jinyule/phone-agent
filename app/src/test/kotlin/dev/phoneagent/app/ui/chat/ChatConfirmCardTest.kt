package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.ApprovalDecided
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The confirmation card in the chat says when what the step sends, or to whom, cannot be checked,
 * and, for a task on the main display, that allowing moves the app to the back.
 */
@RunWith(AndroidJUnit4::class)
class ChatConfirmCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = FakeTask()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
    private val tasks = TaskController(scope) { _, _ -> task.started }
    private val chat = ChatViewModel(tasks) {}

    @After
    fun cancel() = scope.cancel()

    private fun settle() {
        scheduler.runCurrent()
        compose.waitForIdle()
    }

    private fun asked(
        prompt: PromptId,
        card: ConfirmCard,
    ) {
        task.append(ApprovalAsked(prompt, card, 1000))
        task.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
        settle()
    }

    @Test
    fun aCardWhoseSendCannotBeCheckedSaysSoAndOtherCardsDoNot() {
        compose.setContent {
            val view by tasks.view.collectAsState()
            ChatScreen(view, chat, onModels = {})
        }
        chat.send("reply")
        settle()
        task.append(TurnStarted(1))
        task.append(command("reply"))
        task.run.phase.value = Phase.Running(1, 1)
        settle()
        val unverifiable = context.getString(R.string.confirm_unverifiable)
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.OUTWARD, "send the reply", target = "测试甲")

        asked(PromptId("prompt-1"), card.copy(unverifiable = true))
        compose.onNodeWithText("send the reply").assertExists()
        compose.onNodeWithText(unverifiable).assertExists()

        task.append(ApprovalDecided(PromptId("prompt-1"), ConfirmResult.APPROVED))
        asked(PromptId("prompt-2"), card)
        compose.onNodeWithText("send the reply").assertExists()
        compose.onNodeWithText(unverifiable).assertDoesNotExist()
    }

    @Test
    fun aCardOfATaskOnTheMainDisplaySaysAllowingMovesTheAppToTheBackAndOneElsewhereDoesNot() {
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note")
        val waiting =
            ChatState.of(
                listOf(SessionRecord(1, 0, ApprovalAsked(PromptId("prompt-1"), card, 1000))),
                Phase.Waiting(WaitReason.USER, PromptId("prompt-1")),
            )
        var view by mutableStateOf(TaskView(chat = waiting, mainDisplay = SurfacePlan.Main(reason = null)))
        compose.setContent { ChatScreen(view, chat, onModels = {}) }
        val note = context.getString(R.string.confirm_main_returns)

        compose.onNodeWithText("delete the note").assertExists()
        compose.onNodeWithText(note).assertExists()

        view = view.copy(mainDisplay = null)
        compose.waitForIdle()
        compose.onNodeWithText("delete the note").assertExists()
        compose.onNodeWithText(note).assertDoesNotExist()
    }
}
