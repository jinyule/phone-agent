package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.StartAsk
import dev.phoneagent.app.task.StartCancelledException
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.StartQuestions
import dev.phoneagent.app.task.StartTopic
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Commands given back go into the composer once, oldest first, before what was typed there
 * meanwhile: one the next run cannot take yet, because the stopped run still writes the task's
 * log (the chat says what to do; sending it again once the log is free gives it to the next run),
 * and one whose start the user cancelled at its question. Once taken, they do not come back when
 * the chat is left and shown again.
 */
@RunWith(AndroidJUnit4::class)
class ChatGiveBackTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = FakeTask()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
    private val questions = StartQuestions()

    /** Whether a start asks [ask] first, as the app's does for want of an agent display. */
    private var asking = false
    private val ask = StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL))
    private val tasks =
        TaskController(scope, questions) {
            if (asking && questions.ask(ask) == StartOption.CANCEL) throw StartCancelledException()
            task.started
        }
    private val chat = ChatViewModel(tasks) {}

    /** Whether the chat is on screen; it leaves the composition while not. */
    private var showing by mutableStateOf(true)

    @After
    fun cancel() = scope.cancel()

    private fun showChat() =
        compose.setContent {
            val view by tasks.view.collectAsState()
            if (showing) ChatScreen(view, chat, onModels = {})
        }

    /** Shows the chat on a task whose first run took a command and stopped. */
    private fun showStoppedTask() {
        showChat()
        chat.send("open settings")
        settle()
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        settle()
        task.resumeFailure = SessionBusyException("the run before still writes the log")
    }

    /** Sends [command] to start a task and cancels the start at its question. */
    private fun cancelledAtItsQuestion(
        command: String,
        typedMeanwhile: String? = null,
    ) {
        asking = true
        chat.send(command)
        settle()
        val question = checkNotNull(tasks.view.value.question) { "no question asked" }
        typedMeanwhile?.let { input().performTextInput(it) }
        chat.answerStart(question.id, StartOption.CANCEL)
        settle()
    }

    /** Runs the task's work, then lets the chat catch up. */
    private fun settle() {
        scheduler.runCurrent()
        compose.waitForIdle()
    }

    private fun input() = compose.onNodeWithTag(ChatTags.INPUT)

    private fun typed(): String = input().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun aCommandTheStoppedRunStillKeepsOutIsBackInTheComposerAndGoesOnceTheLogIsFree() {
        showStoppedTask()
        input().performTextInput("go on")
        compose.onNodeWithTag(ChatTags.SEND).performClick()
        settle()
        assertEquals("go on", typed())
        compose.onNodeWithText(context.getString(R.string.task_problem_still_saving)).assertExists()
        assertEquals("the composer took it", emptyList<String>(), tasks.view.value.unsent)

        task.resumeFailure = null
        compose.onNodeWithTag(ChatTags.SEND).performClick()
        settle()
        assertEquals("", typed())
        assertEquals(listOf("go on"), task.runs.last().followups)
        compose.onNodeWithText(context.getString(R.string.task_problem_still_saving)).assertDoesNotExist()
    }

    @Test
    fun aCommandGivenBackGoesBeforeWhatWasTypedWhileTheNextRunWasOpened() {
        showStoppedTask()
        val resumeGate = CompletableDeferred<Unit>()
        task.resumeGate = resumeGate
        chat.send("go on")
        settle()
        input().performTextInput("and more")
        resumeGate.complete(Unit)
        settle()
        assertEquals("go on\nand more", typed())
    }

    @Test
    fun aCommandWhoseStartTheUserCancelledIsBackInTheComposer() {
        showChat()
        cancelledAtItsQuestion("open settings")
        assertEquals("open settings", typed())
        assertEquals("the composer took it", emptyList<String>(), tasks.view.value.unsent)
    }

    @Test
    fun whatWasTypedWhileTheStartWasAskedStaysAfterTheCommandWhoseStartWasCancelled() {
        showChat()
        cancelledAtItsQuestion("open settings", typedMeanwhile = "and wifi")
        assertEquals("open settings\nand wifi", typed())
    }

    @Test
    fun commandsGivenBackForBothReasonsComeBackOnceInTheOrderGivenBack() {
        showStoppedTask()
        showing = false
        settle()
        chat.send("one")
        settle()
        chat.newTask()
        settle()
        task.resumeFailure = null
        cancelledAtItsQuestion("two")
        assertEquals("both wait for the composer", listOf("one", "two"), tasks.view.value.unsent)

        showing = true
        settle()
        assertEquals("one\ntwo", typed())
        assertEquals(emptyList<String>(), tasks.view.value.unsent)
    }

    @Test
    fun aCommandGivenBackDoesNotComeBackAfterTheChatIsLeftAndShownAgain() {
        showChat()
        cancelledAtItsQuestion("open settings")
        input().performTextClearance()
        showing = false
        settle()
        showing = true
        settle()
        assertEquals("", typed())
    }
}
