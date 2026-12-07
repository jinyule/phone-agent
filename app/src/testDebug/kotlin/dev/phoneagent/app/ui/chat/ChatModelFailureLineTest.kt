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

    /** A task whose last turn failed with [kind], its display lost if [lost]. */
    private fun failed(
        kind: ModelErrorKind,
        lost: Boolean = false,
    ) = TaskView(
        chat = ChatState(entries = listOf(ChatEntry.ModelFailed(kind)), phase = Phase.Idle),
        displayLost = lost,
    )

    private fun shown(text: String): Boolean = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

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

    /** Per kind: the hint while the task goes on, the hint once it cannot (`null`: none), the way to the settings. */
    private val expectedHints =
        mapOf(
            ModelErrorKind.AUTH to Triple(R.string.model_failed_hint_key, R.string.model_failed_hint_key, true),
            ModelErrorKind.SIGN_IN_EXPIRED to
                Triple(R.string.model_failed_hint_other_model, R.string.model_failed_hint_other_model, true),
            ModelErrorKind.PLAN_NOT_ELIGIBLE to
                Triple(R.string.model_failed_hint_other_model, R.string.model_failed_hint_other_model, true),
            ModelErrorKind.QUOTA_EXCEEDED to
                Triple(R.string.model_failed_hint_quota, R.string.model_failed_hint_quota_short, true),
            ModelErrorKind.RATE_LIMITED to Triple(R.string.model_failed_hint_later, null, false),
            ModelErrorKind.OVERLOADED to Triple(R.string.model_failed_hint_later, null, false),
            ModelErrorKind.SERVER to Triple(R.string.model_failed_hint_later, null, false),
            ModelErrorKind.NETWORK to
                Triple(R.string.model_failed_hint_network, R.string.model_failed_hint_network_short, true),
            ModelErrorKind.CONTEXT_OVERFLOW to
                Triple(R.string.model_failed_hint_too_long, R.string.model_failed_hint_too_long, true),
            ModelErrorKind.INVALID_REQUEST to
                Triple(R.string.model_failed_hint_request, R.string.model_failed_hint_request, true),
            ModelErrorKind.REFUSAL to
                Triple(R.string.model_failed_hint_refusal, R.string.model_failed_hint_refusal, false),
            ModelErrorKind.PREFIX_BINDING_MISMATCH to Triple(R.string.model_failed_hint_again, null, false),
            ModelErrorKind.BAD_RESPONSE to
                Triple(R.string.model_failed_hint_reply, R.string.model_failed_hint_reply_short, true),
        )

    private val inChinese: Context
        get() {
            val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
            return context.createConfigurationContext(chinese)
        }

    /** Every hint [failureHintText] gives: per kind, while the task goes on and once it cannot. */
    private val everyHint: List<Triple<ModelErrorKind, Boolean, Int>> =
        ModelErrorKind.entries.flatMap { kind ->
            listOf(true, false).mapNotNull { continues ->
                failureHintText(kind, continues)?.let { Triple(kind, continues, it) }
            }
        }

    @Test
    fun everyKindSaysWhatToDoAndWhetherTheSettingsAreWhereInBothLanguages() {
        val wrong =
            ModelErrorKind.entries.mapNotNull { kind ->
                val said = Triple(failureHintText(kind, true), failureHintText(kind, false), failureOpensModels(kind))
                if (said == expectedHints.getValue(kind)) null else "$kind: $said"
            }
        val chinese = inChinese
        val untranslated =
            (everyHint.map { it.third } + ModelErrorKind.entries.map(::errorKindText))
                .plus(listOf(R.string.chat_model_failed, R.string.chat_model_retrying))
                .filter { context.getString(it) == chinese.getString(it) }
                .map(::text)

        assertEquals(emptyList<String>(), wrong)
        assertEquals(emptyList<String>(), untranslated)
    }

    /**
     * Once the task's display is lost its next message starts a new task: a failure then keeps
     * what failed, why and the way to the settings, but no hint says to send a message to continue.
     */
    @Test
    fun aFailureOfATaskThatCannotGoOnDoesNotSayToContinue() {
        var view by mutableStateOf(failed(ModelErrorKind.AUTH))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        val wrong =
            ModelErrorKind.entries.flatMap { kind ->
                val (going, ended, opens) = expectedHints.getValue(kind)
                listOf(true, false).mapNotNull { lost ->
                    view = failed(kind, lost)
                    compose.waitForIdle()
                    val hint = if (lost) ended else going
                    val said =
                        listOf(
                            shown(text(R.string.chat_model_failed)),
                            shown(text(errorKindText(kind))),
                            shown(text(R.string.chat_open_models)),
                            hint?.let { shown(text(it)) },
                            shown(text(going)),
                        )
                    val expected = listOf(true, true, opens, hint?.let { true }, !lost || going == ended)
                    if (said == expected) null else "$kind lost=$lost: $said"
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    /** A task keeps the model it started with: every hint that leads to the settings ends with a new task. */
    @Test
    fun everyHintThatLeadsToTheSettingsEndsWithANewTaskInBothLanguages() {
        val chinese = inChinese
        val leading = everyHint.filter { (kind, _, _) -> failureOpensModels(kind) }

        val wrong =
            leading.flatMap { (kind, continues, hint) ->
                listOfNotNull(
                    "$kind continues=$continues: ${text(hint)}".takeIf { "new task" !in text(hint) },
                    "$kind continues=$continues: ${chinese.getString(
                        hint,
                    )}".takeIf { "新开任务" !in chinese.getString(hint) },
                )
            }

        assertEquals("a hint both ways", ModelErrorKind.entries.count(::failureOpensModels) * 2, leading.size)
        assertEquals(emptyList<String>(), wrong)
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
