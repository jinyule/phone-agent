package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * The chat marks a task that runs unattended, as its log started it: what needs the user is
 * refused at once there. A task with someone at the phone has no mark.
 */
@RunWith(AndroidJUnit4::class)
class ChatUnattendedTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
    private val made = mutableListOf<FakeTask>()

    /** The tasks the controller starts, in order: each unattended as the next of these says. */
    private val unattended = ArrayDeque<Boolean>()
    private val tasks =
        TaskController(scope) { _, _ ->
            val task = FakeTask()
            task.log[0] = SessionRecord(1, 0, TaskStarted(SecurityLevel.STANDARD, unattended.removeFirst()))
            made += task
            task.started
        }

    @After
    fun cancel() = scope.cancel()

    private fun settle() {
        scheduler.runCurrent()
        compose.waitForIdle()
    }

    private val mark get() = compose.onNodeWithText(context.getString(R.string.chat_unattended))

    private fun showChat() {
        compose.setContent {
            val view by tasks.view.collectAsState()
            MaterialTheme { ChatScreen(view, actions, actions::openModels) }
        }
    }

    @Test
    fun anUnattendedTaskIsMarked() {
        unattended += true
        showChat()
        mark.assertDoesNotExist()

        tasks.send("check the weather")
        settle()

        mark.assertExists()
    }

    @Test
    fun aTaskSomeoneWatchesIsNotMarked() {
        unattended += false
        showChat()

        tasks.send("check the weather")
        settle()

        assertEquals(1, made.size)
        mark.assertDoesNotExist()
    }

    /** The mark goes with the task shown: an unattended task, then one someone watches, then another unattended. */
    @Test
    fun theMarkFollowsTheTaskShown() {
        unattended += listOf(true, false, true)
        showChat()

        tasks.send("first")
        settle()
        mark.assertExists()

        endShown()
        tasks.send("second")
        settle()
        assertEquals(2, made.size)
        mark.assertDoesNotExist()

        endShown()
        tasks.send("third")
        settle()
        assertEquals("a third task started", emptyList<Boolean>(), unattended.toList())
        mark.assertExists()
    }

    @Test
    fun theMarkIsTranslated() {
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val zh = context.createConfigurationContext(chinese).getString(R.string.chat_unattended)

        assertNotEquals(context.getString(R.string.chat_unattended), zh)
    }

    /** Stops the run of the task shown and forgets the task, so the next command starts a new one. */
    private fun endShown() {
        val task = made.last()
        task.append(TaskStopped(StopCause.USER))
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        settle()
        tasks.newTask()
        settle()
    }
}
