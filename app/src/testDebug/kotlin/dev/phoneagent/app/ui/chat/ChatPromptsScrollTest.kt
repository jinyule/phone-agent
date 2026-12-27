package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.ui.chat.LowChat.Companion.PROMPT
import dev.phoneagent.app.ui.chat.LowChat.Companion.RUNNING_ON_MAIN
import dev.phoneagent.app.ui.chat.LowChat.Companion.SHORT
import dev.phoneagent.core.ids.TaskId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Where the chat's prompts are scrolled to is not carried over: not to another task's prompt, whose
 * id may be the same (each task counts its own), nor to the screen made anew. Both show from the
 * top, what the prompt asks before its buttons.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-mdpi")
class ChatPromptsScrollTest {
    @get:Rule
    val compose = createComposeRule()

    private val chat = LowChat(compose, RecordingChatActions())
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Scrolls the confirmation to its buttons. */
    private fun scrollToButtons() {
        val approve = hasText(context.getString(R.string.confirm_approve)) and hasClickAction()
        compose.onAllNodes(approve).onFirst().performScrollTo()
        compose.waitForIdle()
    }

    private fun titleShown(): Boolean {
        val title = chat.placed(hasText(context.getString(R.string.confirm_title)))
        return (title?.boundsInRoot?.height ?: 0f) > 0f
    }

    @Test
    fun anotherTasksPromptOfTheSameIdShowsFromItsTop() {
        chat.show()
        chat.at(SHORT, RUNNING_ON_MAIN.confirming(PROMPT))
        scrollToButtons()
        val scrolled = titleShown()

        chat.at(SHORT, RUNNING_ON_MAIN.copy(task = TaskId("task-b")).confirming(PROMPT))

        assertEquals(
            "title shown, once scrolled, then for the other task",
            listOf(false, true),
            listOf(scrolled, titleShown()),
        )
    }

    @Test
    fun thePromptShowsFromItsTopOnceTheStateIsRestored() {
        val restoration = StateRestorationTester(compose)
        chat.show(restoration::setContent)
        chat.at(SHORT, RUNNING_ON_MAIN.confirming(PROMPT))
        scrollToButtons()
        val scrolled = titleShown()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        assertEquals("title shown, once scrolled, then restored", listOf(false, true), listOf(scrolled, titleShown()))
    }
}
