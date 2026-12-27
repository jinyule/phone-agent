package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The dialog the main display's banner on one line opens is the task's: it stays open while the
 * task is shown, its chat changing, and once the screen's state is restored (the activity made
 * anew, the process too) with the task still there; another task's banner, also one shown after
 * the process was made anew, starts closed.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatBannerTaskTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()
    private val restoration = StateRestorationTester(compose)

    private var view by mutableStateOf(onMain(FIRST))

    /**
     * What the screen made anew shows in place of [view], `null` for [view]: not state, so the
     * state is saved while [view] is still shown, as when the process is ended in the background.
     */
    private var madeAnewWith: TaskView? = null

    /** The chat at the largest font scale on a short window, the banner on one line; opens its dialog. */
    private fun showAndOpen() {
        RuntimeEnvironment.setFontScale(LARGEST)
        restoration.setContent {
            // Read first, so a change to it shows also once the screen was made anew with another view.
            val current = view
            MaterialTheme {
                Box(
                    Modifier.size(WIDTH.dp, SHORT.dp),
                ) { ChatScreen(madeAnewWith ?: current, actions, actions::openModels) }
            }
        }
        compose.waitForIdle()
        compose
            .onAllNodes(hasText(context.getString(R.string.main_banner)) and !hasAnyAncestor(isDialog()))
            .onFirst()
            .performClick()
        compose.waitForIdle()
        assertEquals("dialogs once the banner is tapped", 1, dialogs())
    }

    private fun dialogs(): Int = compose.onAllNodes(isDialog()).fetchSemanticsNodes().size

    @Test
    @Config(qualifiers = "w360dp-h260dp")
    fun theDialogStaysOpenWhileTheTaskIsShownAndAnotherTasksStartsClosed() {
        showAndOpen()

        view = onMain(FIRST, "check the weather", "it is sunny")
        compose.waitForIdle()
        val sameTask = dialogs()
        view = onMain(SECOND)
        compose.waitForIdle()

        assertEquals("dialogs for the same task, then for another", listOf(1, 0), listOf(sameTask, dialogs()))
    }

    @Test
    @Config(qualifiers = "w360dp-h260dp")
    fun theDialogStaysOpenOnceTheStateIsRestoredWithTheTaskStillThere() {
        showAndOpen()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals("dialogs once restored", 1, dialogs())
    }

    /** The process made anew has no task; the next task on the main display is another. */
    @Test
    @Config(qualifiers = "w360dp-h260dp")
    fun aTaskShownOnceTheProcessIsMadeAnewStartsClosed() {
        showAndOpen()

        madeAnewWith = TaskView()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        val restored = dialogs()
        madeAnewWith = null
        view = onMain(SECOND)
        compose.waitForIdle()

        assertEquals(
            "dialogs once restored without a task, then with the next",
            listOf(0, 0),
            listOf(restored, dialogs()),
        )
    }
}

private val FIRST = TaskId("task-a")
private val SECOND = TaskId("task-b")

/** [task], which the computer started, running on the main display with [said] in its chat. */
private fun onMain(
    task: TaskId,
    vararg said: String,
) = TaskView(
    chat = ChatState(entries = said.map { ChatEntry.UserText(it) }, phase = Phase.Running(1, 1)),
    mainDisplay = SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY),
    task = task,
    origin = TaskOrigin.RUN,
)

private const val WIDTH = 360
private const val SHORT = 260
private const val LARGEST = 2f
