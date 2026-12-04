package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeTask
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
 * A command the next run cannot take yet, because the stopped run still writes the task's log,
 * goes back into the composer, before what was typed there meanwhile, and the chat says what to
 * do; sending it again once the log is free gives it to the next run.
 */
@RunWith(AndroidJUnit4::class)
class ChatGiveBackTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = FakeTask()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
    private val tasks = TaskController(scope) { task.started }
    private val chat = ChatViewModel(tasks) {}

    @After
    fun cancel() = scope.cancel()

    /** Shows the chat on a task whose first run took a command and stopped. */
    private fun showStoppedTask() {
        compose.setContent {
            val view by tasks.view.collectAsState()
            ChatScreen(view, chat, onModels = {})
        }
        chat.send("open settings")
        settle()
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        settle()
        task.resumeFailure = SessionBusyException("the run before still writes the log")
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
}
