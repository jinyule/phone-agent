package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TurnStarted
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import dev.phoneagent.app.ui.settings.kindText as errorKindText

/** What the chat says of a turn a failed model request ended, and of a request being retried. */
@RunWith(AndroidJUnit4::class)
class ChatModelFailureLineTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private fun text(id: Int): String = context.getString(id)

    /** The chat of [events] (seq 1, 2, …) while its run works. */
    private fun running(events: List<SessionEvent>): ChatState =
        ChatState.of(events.mapIndexed { index, event -> SessionRecord(index + 1L, 0, event) }, Phase.Running(1, 1))

    private fun failed(kind: ModelErrorKind) =
        TaskView(chat = ChatState(entries = listOf(ChatEntry.ModelFailed(kind)), phase = Phase.Idle))

    @Test
    fun aFailureSaysWhatFailedWhyAndWhatToDoAndLeadsToTheSettings() {
        compose.setContent { MaterialTheme { ChatScreen(failed(ModelErrorKind.AUTH), actions, actions::openModels) } }

        compose.onNodeWithText(text(R.string.chat_model_failed)).assertExists()
        compose.onNodeWithText(text(R.string.kind_auth)).assertExists()
        compose.onNodeWithText(text(R.string.model_failed_hint_key)).assertExists()
        compose.onNodeWithText(text(R.string.chat_open_models)).performClick()
        assertEquals(1, actions.models)
    }

    @Test
    fun aFailureTheSettingsCannotHelpWithOffersNoWayThere() {
        compose.setContent {
            MaterialTheme { ChatScreen(failed(ModelErrorKind.RATE_LIMITED), actions, actions::openModels) }
        }

        compose.onNodeWithText(text(R.string.kind_rate_limited)).assertExists()
        compose.onNodeWithText(text(R.string.model_failed_hint_later)).assertExists()
        compose.onNodeWithText(text(R.string.chat_open_models)).assertDoesNotExist()
    }

    @Test
    fun everyKindSaysWhatToDoAndWhetherTheSettingsAreWhereInBothLanguages() {
        val expected =
            mapOf(
                ModelErrorKind.AUTH to (R.string.model_failed_hint_key to true),
                ModelErrorKind.SIGN_IN_EXPIRED to (R.string.model_failed_hint_other_model to true),
                ModelErrorKind.PLAN_NOT_ELIGIBLE to (R.string.model_failed_hint_other_model to true),
                ModelErrorKind.QUOTA_EXCEEDED to (R.string.model_failed_hint_quota to true),
                ModelErrorKind.RATE_LIMITED to (R.string.model_failed_hint_later to false),
                ModelErrorKind.OVERLOADED to (R.string.model_failed_hint_later to false),
                ModelErrorKind.SERVER to (R.string.model_failed_hint_later to false),
                ModelErrorKind.NETWORK to (R.string.model_failed_hint_network to true),
                ModelErrorKind.CONTEXT_OVERFLOW to (R.string.model_failed_hint_too_long to true),
                ModelErrorKind.INVALID_REQUEST to (R.string.model_failed_hint_request to true),
                ModelErrorKind.REFUSAL to (R.string.model_failed_hint_refusal to false),
                ModelErrorKind.PREFIX_BINDING_MISMATCH to (R.string.model_failed_hint_again to false),
                ModelErrorKind.BAD_RESPONSE to (R.string.model_failed_hint_reply to true),
            )
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val inChinese = context.createConfigurationContext(chinese)

        val wrong =
            ModelErrorKind.entries.mapNotNull { kind ->
                val (hint, opens) = expected.getValue(kind)
                val said = failureHintText(kind) to failureOpensModels(kind)
                if (said == (hint to opens)) null else "$kind: ${text(said.first)} / ${said.second}"
            }
        val untranslated =
            ModelErrorKind.entries
                .flatMap { listOf(failureHintText(it), errorKindText(it)) }
                .plus(listOf(R.string.chat_model_failed, R.string.chat_model_retrying))
                .filter { context.getString(it) == inChinese.getString(it) }
                .map(::text)

        assertEquals(emptyList<String>(), wrong)
        assertEquals(emptyList<String>(), untranslated)
    }

    @Test
    fun theStatusRowSaysTheRetryWhileItIsWaitedForAndGoesBackOnceItSucceeds() {
        val retrying =
            listOf<SessionEvent>(
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                TurnStarted(1),
                command("open settings"),
                StepStarted(1, 1),
                AssistantAttempt(1, ModelErrorKind.OVERLOADED, "provider overloaded"),
                RequestRetry(2, 500, ModelErrorKind.OVERLOADED),
            )
        val replied =
            AssistantMessage(2, ProviderId("p"), ModelId("m"), listOf(Part.Text("Done.")), StopReason.END_TURN)
        var view by mutableStateOf(TaskView(chat = running(retrying)))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        compose.onNodeWithText(text(R.string.chat_model_retrying)).assertExists()
        compose.onNodeWithText(text(R.string.chat_working)).assertDoesNotExist()
        view = TaskView(chat = running(retrying + replied))
        compose.onNodeWithText(text(R.string.chat_working)).assertExists()
        compose.onNodeWithText(text(R.string.chat_model_retrying)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.chat_model_failed)).assertDoesNotExist()
    }

    @Test
    fun aRetryLeftInTheLogOfARunThatIsNotRunningIsNotSaid() {
        val chat =
            chatOf(
                Phase.Idle,
                null,
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                TurnStarted(1),
                StepStarted(1, 1),
                AssistantAttempt(1, ModelErrorKind.NETWORK, "network: timeout"),
                RequestRetry(2, 500, ModelErrorKind.NETWORK),
            )

        assertEquals(true, chat.retrying)
        assertEquals(R.string.chat_working, statusLineText(TaskView(chat = chat)))
    }
}
