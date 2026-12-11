package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ports.Question
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What the composer says it does with a command. */
@RunWith(AndroidJUnit4::class)
class ChatComposerTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = FakeTask()
    private val scope = CoroutineScope(StandardTestDispatcher() + Job())
    private val chat = ChatViewModel(TaskController(scope) { _, _ -> task.started }) {}
    private val view = mutableStateOf(TaskView())

    @After
    fun cancel() = scope.cancel()

    private fun said(text: Int) = compose.onNodeWithText(context.getString(text))

    @Test
    fun withAComputersTaskShownItSaysACommandStopsTheComputer() {
        compose.setContent { ChatScreen(view.value, chat, onModels = {}) }
        said(R.string.chat_input_hint).assertExists()
        said(R.string.chat_computer_hint).assertDoesNotExist()

        view.value = TaskView(origin = TaskOrigin.COMPUTER)
        compose.waitForIdle()
        said(R.string.chat_computer_hint).assertExists()
        said(R.string.chat_input_hint).assertDoesNotExist()

        view.value = TaskView()
        compose.waitForIdle()
        said(R.string.chat_input_hint).assertExists()
    }

    @Test
    fun aQuestionIsAnsweredHereUnlessTheTaskIsTheComputers() {
        val prompt = PromptId("prompt-1")
        val asking =
            ChatState(
                prompts = mapOf(prompt to PendingPrompt.Ask(prompt, Question("which?"))),
                phase = Phase.Waiting(WaitReason.USER, prompt),
            )
        compose.setContent { ChatScreen(view.value, chat, onModels = {}) }
        view.value = TaskView(chat = asking)
        compose.waitForIdle()
        said(R.string.chat_answer_hint).assertExists()

        view.value = TaskView(chat = asking, origin = TaskOrigin.COMPUTER)
        compose.waitForIdle()
        said(R.string.chat_computer_hint).assertExists()
        said(R.string.chat_answer_hint).assertDoesNotExist()
    }

    @Test
    fun aTaskTheComputerStartedTakesAnswersHereButACommandStopsIt() {
        val prompt = PromptId("prompt-1")
        val asking =
            ChatState(
                prompts = mapOf(prompt to PendingPrompt.Ask(prompt, Question("which?"))),
                phase = Phase.Waiting(WaitReason.USER, prompt),
            )
        compose.setContent { ChatScreen(view.value, chat, onModels = {}) }
        view.value = TaskView(origin = TaskOrigin.RUN)
        compose.waitForIdle()
        said(R.string.chat_computer_hint).assertExists()
        said(R.string.chat_input_hint).assertDoesNotExist()

        view.value = TaskView(chat = asking, origin = TaskOrigin.RUN)
        compose.waitForIdle()
        said(R.string.chat_answer_hint).assertExists()
        said(R.string.chat_computer_hint).assertDoesNotExist()
    }
}
