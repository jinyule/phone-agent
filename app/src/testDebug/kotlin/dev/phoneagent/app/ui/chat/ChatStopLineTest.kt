package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.Locale

/**
 * What the chat says of a stopped run: why it stopped, and what the next message does only where
 * one thing says it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class ChatStopLineTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private fun text(id: Int): String = context.getString(id)

    /** A task stopped for [cause], its display lost unless [lost] is false. */
    private fun stopped(
        cause: StopCause,
        lost: Boolean = true,
    ) = TaskView(
        chat = ChatState(entries = listOf(ChatEntry.Stopped(cause)), phase = Phase.Stopped(cause)),
        problem = TaskProblem.DISPLAY_LOST.takeIf { lost },
        displayLost = lost,
    )

    @Test
    fun aRunStoppedWithItsDisplayLostSaysWhyAndOnlyTheProblemSaysWhatTheNextMessageDoes() {
        var view by mutableStateOf(stopped(StopCause.ERROR))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        compose.onNodeWithText(text(R.string.task_problem_display_lost)).assertExists()
        compose.onNodeWithText(text(stopText(StopCause.ERROR, continues = false))).assertExists()
        compose.onNodeWithText(text(R.string.stopped_error)).assertDoesNotExist()
        view = stopped(StopCause.USER)
        compose.onNodeWithText(text(stopText(StopCause.USER, continues = false))).assertExists()
        compose.onNodeWithText(text(R.string.stopped_user)).assertDoesNotExist()
        view = stopped(StopCause.ERROR, lost = false)
        compose.onNodeWithText(text(R.string.stopped_error)).assertExists()
    }

    /**
     * A task's run stopped with its display lost, then its log could not be read (another problem
     * shown), then the next message sent: the stop says only why throughout, and that message
     * starts a new task.
     */
    @Test
    fun theStopOfALostDisplaySaysOnlyWhyWhateverIsShownAfter() {
        val seen = mutableListOf<TaskView>()
        var tasks = 0
        runTest {
            val made = mutableListOf<FakeTask>()
            val controller = TaskController(backgroundScope) { _, _ -> FakeTask().also(made::add).started }
            controller.send("a")
            runCurrent()
            val old = made.single()
            old.displayGone.value = true
            runCurrent()
            old.append(TaskStopped(StopCause.ERROR))
            old.run.phase.value = Phase.Stopped(StopCause.ERROR)
            runCurrent()
            old.readFailure = IOException("the log cannot be read")
            old.append(command("x"), silently = true)
            old.append(TurnStarted(2))
            runCurrent()
            seen += controller.view.value
            controller.send("b")
            seen += controller.view.value
            runCurrent()
            tasks = made.size
        }
        var view by mutableStateOf(seen[0])
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val ended = text(stopText(StopCause.ERROR, continues = false))
        val going = text(stopText(StopCause.ERROR, continues = true))

        assertEquals("another problem shown", TaskProblem.STORAGE, seen[0].problem)
        compose.onNodeWithText(ended).assertExists()
        compose.onNodeWithText(going).assertDoesNotExist()
        view = seen[1]
        assertNull("none while the next message is on its way", seen[1].problem)
        compose.onNodeWithText(ended).assertExists()
        compose.onNodeWithText(going).assertDoesNotExist()
        assertEquals("the next message started a new task", 2, tasks)
    }

    /**
     * A task's display was lost, then its log could not be read: the storage problem is shown, and
     * the loss still says that the next message starts a new task, which it does.
     */
    @Test
    fun aLostDisplayStillSaysTheNextMessageStartsANewTaskAfterAStorageProblem() {
        val seen = mutableListOf<TaskView>()
        var tasks = 0
        runTest {
            val made = mutableListOf<FakeTask>()
            val controller = TaskController(backgroundScope) { _, _ -> FakeTask().also(made::add).started }
            controller.send("a")
            runCurrent()
            val old = made.single()
            old.displayGone.value = true
            runCurrent()
            old.append(TaskStopped(StopCause.ERROR))
            old.run.phase.value = Phase.Stopped(StopCause.ERROR)
            runCurrent()
            seen += controller.view.value
            old.readFailure = IOException("the log cannot be read")
            old.append(command("x"), silently = true)
            old.append(TurnStarted(2))
            runCurrent()
            seen += controller.view.value
            controller.send("b")
            runCurrent()
            tasks = made.size
        }
        var view by mutableStateOf(seen[0])
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val lost = text(R.string.task_problem_display_lost)

        assertEquals(1, compose.onAllNodesWithText(lost).fetchSemanticsNodes().size)
        view = seen[1]
        assertEquals("the storage problem shown", TaskProblem.STORAGE, seen[1].problem)
        compose.onNodeWithText(text(R.string.task_problem_storage)).assertExists()
        compose.onNodeWithText(lost).assertExists()
        assertEquals("the next message started a new task", 2, tasks)
    }

    /**
     * Whatever problem comes after the display was lost, the loss is still told; without a loss,
     * a problem is told alone.
     */
    @Test
    fun everyProblemAfterALostDisplayKeepsTheLossTold() {
        var view by mutableStateOf(TaskView())
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val lost = text(R.string.task_problem_display_lost)

        val wrong =
            TaskProblem.entries.flatMap { problem ->
                listOf(true, false).mapNotNull { displayLost ->
                    view = TaskView(problem = problem, displayLost = displayLost)
                    compose.waitForIdle()
                    val told = compose.onAllNodesWithText(text(problemText(problem))).fetchSemanticsNodes().size
                    val loss = compose.onAllNodesWithText(lost).fetchSemanticsNodes().size
                    // The loss's own problem is the one text: told once, either way.
                    val expected = listOf(1, if (displayLost || problem == TaskProblem.DISPLAY_LOST) 1 else 0)
                    "$problem $displayLost: ${listOf(told, loss)}".takeIf { listOf(told, loss) != expected }
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    /**
     * A command to a task a computer opened, or started with a command of its own, stops the
     * computer's work and starts a new task (the composer says so): its stops say only why, its
     * display kept; the user's own task's say that the next message continues it.
     */
    @Test
    fun aStopOfATaskTheComputerOpenedSaysOnlyWhy() {
        var view by mutableStateOf(TaskView())
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        val wrong =
            TaskOrigin.entries.flatMap { origin ->
                StopCause.entries.mapNotNull { cause ->
                    view = stopped(cause, lost = false).copy(origin = origin)
                    compose.waitForIdle()
                    val going = text(stopText(cause, continues = true))
                    val ended = text(stopText(cause, continues = false))
                    val said = listOf(going, ended).map { compose.onAllNodesWithText(it).fetchSemanticsNodes().size }
                    val expected = if (origin == TaskOrigin.CHAT) listOf(1, 0) else listOf(0, 1)
                    if (said == expected) null else "$cause $origin: $said"
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun everyStopSaysWhyWithAndWithoutTheNextStepInEachLanguage() {
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val inChinese = context.createConfigurationContext(chinese)

        for (continues in listOf(true, false)) {
            val english = StopCause.entries.map { context.getString(stopText(it, continues)) }
            val zh = StopCause.entries.map { inChinese.getString(stopText(it, continues)) }

            assertEquals(english.toString(), StopCause.entries.size, english.toSet().size)
            assertEquals(zh.toString(), StopCause.entries.size, zh.toSet().size)
            assertEquals("translated: $zh", emptySet<String>(), english.toSet() intersect zh.toSet())
        }
        for (cause in StopCause.entries) {
            for (language in listOf(context, inChinese)) {
                val going = language.getString(stopText(cause, continues = true))
                val ended = language.getString(stopText(cause, continues = false))
                assertTrue("$going / $ended", going != ended && going.startsWith(ended))
            }
        }
    }
}
