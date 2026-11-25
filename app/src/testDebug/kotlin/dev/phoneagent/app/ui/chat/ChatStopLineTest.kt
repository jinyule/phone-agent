package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.session.StopCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * What the chat says of a stopped run: why it stopped, and what the next message does only where
 * one thing says it.
 */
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
