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
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The tasks that run unattended are the computer's: one it started (`task_run`) and its own tool
 * task. The chat marks each once its run is shown, and keeps the mark once the run stopped, also
 * after the task became the phone's own (its server closed), as it still runs unattended.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class ChatUnattendedSourcesTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    /** A task whose log starts it unattended. */
    private fun unattended(id: String): FakeTask =
        FakeTask(id = TaskId(id)).also { it.log[0] = SessionRecord(1, 0, TaskStarted(SecurityLevel.STANDARD, true)) }

    /** How many unattended marks the chat shows for each of [views]. */
    private fun marks(views: List<TaskView>): List<Int> {
        var view by mutableStateOf(TaskView())
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val mark = context.getString(R.string.chat_unattended)
        return views.map {
            view = it
            compose.waitForIdle()
            compose.onAllNodesWithText(mark).fetchSemanticsNodes().size
        }
    }

    private var starts = 0

    /**
     * The views of a task the computer started unattended: while it runs; once its server closed
     * and its run stopped (the task is the phone's own now); once the user continued it.
     */
    private fun startedThenHandedOver(): List<TaskView> {
        val seen = mutableListOf<TaskView>()
        runTest {
            val task = unattended("run-1")
            val tasks =
                TaskController(backgroundScope) { _, _ ->
                    starts++
                    task.started
                }
            tasks.serve(FakeExternal())
            runCurrent()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertTrue(call.getCompleted() is RunStart.Started)
            task.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            seen += tasks.view.value
            tasks.serve(null)
            runCurrent()
            task.append(TaskStopped(StopCause.SERVER_CLOSED))
            task.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            seen += tasks.view.value
            tasks.send("go on")
            runCurrent()
            seen += tasks.view.value
        }
        return seen
    }

    @Test
    fun aTaskTheComputerStartedIsMarked() {
        val running = startedThenHandedOver().first()

        assertEquals(TaskOrigin.RUN, running.origin)
        assertEquals(listOf(1), marks(listOf(running)))
    }

    @Test
    fun aTaskTheComputerStartedKeepsTheMarkOnceStoppedAndHandedToThePhone() {
        val (_, stopped, continued) = startedThenHandedOver()

        assertEquals(listOf(TaskOrigin.CHAT, TaskOrigin.CHAT), listOf(stopped.origin, continued.origin))
        assertTrue("stopped", stopped.chat?.phase is Phase.Stopped)
        assertEquals("the same task went on", 1, starts)
        assertEquals(listOf(1, 1), marks(listOf(stopped, continued)))
    }

    /** The computer's own tool task: no mark before its first run is shown, a mark once it is. */
    @Test
    fun theComputersToolTaskIsMarkedOnceItsRunIsShown() {
        val seen = mutableListOf<TaskView>()
        runTest {
            val id = TaskId("tool-1")
            val tool = unattended(id.value)
            val external = FakeExternal()
            val tasks = TaskController(backgroundScope) { _, _ -> error("the chat starts no task here") }
            tasks.serve(external)
            runCurrent()
            assertTrue(tasks.claimForClient(id, tool))
            seen += tasks.view.value
            external.latest.value = tool.run
            tool.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            seen += tasks.view.value
        }

        assertEquals(listOf(TaskOrigin.COMPUTER, TaskOrigin.COMPUTER), seen.map { it.origin })
        assertEquals(listOf(0, 1), marks(seen))
    }
}
