package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Once a task's agent display is lost, the chat says that the next message starts a new task
 * until one does: not while that message is on its way, and again when a stop drops it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class ChatLostDisplayTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    /**
     * The views of a run whose display is lost as it runs, by step: lost, the next message sent,
     * that message dropped by a stop, and the message after it.
     */
    private val views = mutableMapOf<String, TaskView>()
    private var tasks = 0

    private fun lostThenSentThenStopped() =
        runTest {
            val made = mutableListOf<FakeTask>()
            val controller = TaskController(backgroundScope) { _, _ -> FakeTask().also(made::add).started }
            controller.send("a")
            runCurrent()
            val old = made.single()
            old.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            old.displayGone.value = true
            runCurrent()
            views["lost"] = controller.view.value
            controller.send("b")
            runCurrent()
            views["sent"] = controller.view.value
            controller.stop()
            runCurrent()
            old.append(TaskStopped(StopCause.ERROR))
            old.run.phase.value = Phase.Stopped(StopCause.ERROR)
            runCurrent()
            views["dropped"] = controller.view.value
            controller.send("c")
            runCurrent()
            views["next"] = controller.view.value
            tasks = made.size
        }

    /** How many times each view of [steps] tells the loss. */
    private fun told(vararg steps: String): List<Int> {
        var view by mutableStateOf(TaskView())
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val lost = context.getString(R.string.task_problem_display_lost)
        return steps.map { step ->
            view = views.getValue(step)
            compose.waitForIdle()
            compose.onAllNodesWithText(lost).fetchSemanticsNodes().size
        }
    }

    @Test
    fun theLossIsNotToldWhileTheNextMessageIsOnItsWay() {
        lostThenSentThenStopped()

        assertEquals(1, views.getValue("sent").queued)
        assertEquals(listOf(1, 0), told("lost", "sent"))
    }

    @Test
    fun theLossIsToldAgainOnceAStopDropsTheNextMessageUntilANewTaskStarts() {
        lostThenSentThenStopped()

        assertEquals(listOf(1, 0), told("dropped", "next"))
        assertEquals("the message after the stop started a new task", 2, tasks)
    }

    /** The loss comes first, above the problem that came after it. */
    @Test
    fun theLossIsShownAboveTheProblemThatCameAfterIt() {
        val later = TaskProblem.entries - TaskProblem.DISPLAY_LOST

        val shown = later.map { shownProblems(TaskView(problem = it, displayLost = true)) }

        assertEquals(later.map { listOf(TaskProblem.DISPLAY_LOST, it) }, shown)
    }
}
