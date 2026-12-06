package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.StartAsk
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.StartQuestion
import dev.phoneagent.app.task.StartTopic
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * What the chat shows of where a task runs: the question before a task runs on the main display
 * for want of an agent display, the banner while it runs there, and a cancelled command given back.
 */
@RunWith(AndroidJUnit4::class)
class ChatStartTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private fun text(id: Int): String = context.getString(id)

    private fun show(view: TaskView) {
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
    }

    private fun question(reason: SurfaceUnavailableReason) =
        StartQuestion(2, StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL), reason))

    @Test
    fun aQuestionBeforeTheStartSaysWhyAndItsButtonsAnswerIt() {
        show(TaskView(starting = true, queued = 1, question = question(SurfaceUnavailableReason.API_TOO_OLD)))

        compose.onNodeWithText(text(R.string.start_main_title)).assertExists()
        compose.onNodeWithText(text(R.string.start_main_body)).assertExists()
        compose.onNodeWithText(text(R.string.main_reason_api_too_old)).assertExists()
        compose.onNodeWithText(text(R.string.start_continue)).performClick()
        compose.onNodeWithText(text(R.string.start_cancel)).performClick()

        assertEquals(listOf(2L to StartOption.CONTINUE, 2L to StartOption.CANCEL), actions.startAnswers)
    }

    @Test
    fun everyReasonForWantOfAnAgentDisplayHasItsOwnWordsInEachLanguage() {
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val inChinese = context.createConfigurationContext(chinese)

        val english = SurfaceUnavailableReason.entries.map { context.getString(mainReasonText(it)) }
        val zh = SurfaceUnavailableReason.entries.map { inChinese.getString(mainReasonText(it)) }

        assertEquals(english.toString(), SurfaceUnavailableReason.entries.size, english.toSet().size)
        assertEquals(zh.toString(), SurfaceUnavailableReason.entries.size, zh.toSet().size)
        assertEquals("translated: $zh", emptySet<String>(), english.toSet() intersect zh.toSet())
    }

    @Test
    fun aTaskOnTheMainDisplaySaysSoAtTheTopAndWhy() {
        show(
            TaskView(
                chatOf(Phase.Running(1, 1), null),
                mainDisplay = SurfacePlan.Main(SurfaceUnavailableReason.CREATE_FAILED),
            ),
        )

        compose.onNodeWithText(text(R.string.main_banner)).assertExists()
        compose.onNodeWithText(text(R.string.main_reason_create_failed)).assertExists()
    }

    @Test
    fun aTaskOnTheMainDisplayByChoiceSaysSoWithoutAReason() {
        show(TaskView(chatOf(Phase.Running(1, 1), null), mainDisplay = SurfacePlan.Main(reason = null)))

        compose.onNodeWithText(text(R.string.main_banner)).assertExists()
        SurfaceUnavailableReason.entries.forEach {
            compose
                .onNodeWithText(
                    text(mainReasonText(it)),
                ).assertDoesNotExist()
        }
    }

    @Test
    fun aTaskOnAnAgentDisplayShowsNoBanner() {
        show(TaskView(chatOf(Phase.Running(1, 1), null)))

        compose.onNodeWithText(text(R.string.main_banner)).assertDoesNotExist()
    }

    @Test
    fun aCancelledCommandComesBackToAnEmptyComposerAndLeavesTypedTextAlone() {
        var view by mutableStateOf(TaskView())
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        view = TaskView(returned = "open the mail")
        compose.waitForIdle()
        val givenBack = compose.onNodeWithTag(ChatTags.INPUT)
        givenBack.assertTextEquals("open the mail")
        givenBack.performTextReplacement("")
        givenBack.performTextInput("typed")
        view = TaskView()
        compose.waitForIdle()
        view = TaskView(returned = "another")
        compose.waitForIdle()

        compose.onNodeWithTag(ChatTags.INPUT).assertTextEquals("typed")
    }
}
