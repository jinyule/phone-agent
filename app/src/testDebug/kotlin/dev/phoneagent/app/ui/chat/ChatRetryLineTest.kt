package dev.phoneagent.app.ui.chat

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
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
import dev.phoneagent.core.agent.WaitReason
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
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TurnStarted
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import dev.phoneagent.app.ui.settings.kindText as errorKindText

/** What the chat's status row says while a failed model request is retried. */
@RunWith(AndroidJUnit4::class)
class ChatRetryLineTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private fun text(id: Int): String = context.getString(id)

    /** The chat of [events] (seq 1, 2, …) in [phase]. */
    private fun chat(
        events: List<SessionEvent>,
        phase: Phase = Phase.Running(1, 1),
    ): ChatState = ChatState.of(events.mapIndexed { index, event -> SessionRecord(index + 1L, 0, event) }, phase)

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
        var view by mutableStateOf(TaskView(chat = chat(retrying)))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        compose.onNodeWithText(text(R.string.chat_model_retrying)).assertExists()
        compose.onNodeWithText(text(R.string.chat_working)).assertDoesNotExist()
        view = TaskView(chat = chat(retrying + replied))
        compose.onNodeWithText(text(R.string.chat_working)).assertExists()
        compose.onNodeWithText(text(R.string.chat_model_retrying)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.chat_model_failed)).assertDoesNotExist()
    }

    /** A retry left in the log (a stop past its deadline, a log that failed) is said only while the run works. */
    @Test
    fun aRetryLeftInTheLogIsSaidOnlyWhileTheRunWorks() {
        val events =
            listOf<SessionEvent>(
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                TurnStarted(1),
                StepStarted(1, 1),
                AssistantAttempt(1, ModelErrorKind.NETWORK, "network: timeout"),
                RequestRetry(2, 500, ModelErrorKind.NETWORK),
            )
        val phases =
            listOf(
                Phase.Running(1, 1),
                Phase.Idle,
                Phase.Done,
                Phase.Stopped(StopCause.USER),
                Phase.Waiting(WaitReason.LOCK, null),
            )

        val wrong =
            phases.mapNotNull { phase ->
                val left = chat(events, phase)
                val retrySaid = statusLineText(TaskView(chat = left)) == R.string.chat_model_retrying
                if (left.retrying && retrySaid == (phase is Phase.Running)) null else "$phase: retry said $retrySaid"
            }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun theStatusRowIsAnnouncedPolitely() {
        val chat =
            chat(
                listOf(
                    TaskStarted(SecurityLevel.STANDARD, unattended = false),
                    TurnStarted(1),
                    command("open settings"),
                    StepStarted(1, 1),
                    AssistantAttempt(1, ModelErrorKind.OVERLOADED, "provider overloaded"),
                    RequestRetry(2, 500, ModelErrorKind.OVERLOADED),
                ),
            )
        compose.setContent { MaterialTheme { ChatScreen(TaskView(chat = chat), actions, actions::openModels) } }

        compose
            .onNodeWithText(text(R.string.chat_model_retrying))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }
}
