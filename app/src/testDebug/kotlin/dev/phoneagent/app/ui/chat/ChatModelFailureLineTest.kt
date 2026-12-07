@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // runCurrent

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
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import dev.phoneagent.app.ui.settings.kindText as errorKindText

/** What the chat says of a turn a failed model request ended. */
@RunWith(AndroidJUnit4::class)
class ChatModelFailureLineTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = RecordingChatActions()

    private fun text(id: Int): String = context.getString(id)

    /** A task opened by [origin] whose last turn failed with [kind], its display lost if [lost]. */
    private fun failed(
        kind: ModelErrorKind,
        lost: Boolean = false,
        origin: TaskOrigin = TaskOrigin.CHAT,
    ) = TaskView(
        chat = ChatState(entries = listOf(ChatEntry.ModelFailed(kind)), phase = Phase.Idle),
        displayLost = lost,
        origin = origin,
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

    /**
     * A command to a task a computer opened, or started with a command of its own, stops the
     * computer's work and starts a new task (the composer says so): its failures do not say to send
     * a message to continue either, its display kept; the user's own task's do.
     */
    @Test
    fun aFailureOfATaskTheComputerOpenedDoesNotSayToContinue() {
        var view by mutableStateOf(failed(ModelErrorKind.AUTH))
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }

        val wrong =
            TaskOrigin.entries.flatMap { origin ->
                ModelErrorKind.entries.mapNotNull { kind ->
                    val (going, ended, _) = expectedHints.getValue(kind)
                    view = failed(kind, origin = origin)
                    compose.waitForIdle()
                    val continues = origin == TaskOrigin.CHAT
                    val hint = if (continues) going else ended
                    val said = listOf(hint?.let { shown(text(it)) }, shown(text(going)))
                    val expected = listOf(hint?.let { true }, continues || going == ended)
                    if (said == expected) null else "$kind $origin: $said"
                }
            }

        assertEquals(emptyList<String>(), wrong)
    }

    /**
     * A task the computer started with a command fails on the quota, its display kept: the card does
     * not say to send a message once the quota is back, since that message stops the task and
     * starts a new one.
     */
    @Test
    fun theQuotaFailureOfATaskTheComputerStartedSaysToStartANewTask() =
        runTest(timeout = 15.seconds) {
            val computer = FakeTask(id = TaskId("computer-run"))
            val phone = FakeTask(id = TaskId("phone-task"))
            val tasks =
                TaskController(backgroundScope) { _, options ->
                    if (options == TaskOptions()) phone.started else computer.started
                }
            tasks.serve(FakeExternal())
            runCurrent()
            val started = async { tasks.run("first", TaskOptions(unattended = true)) }
            runCurrent()
            started.await()
            computer.append(TurnStarted(1))
            computer.append(command("first"))
            computer.append(StepStarted(1, 1))
            computer.append(AssistantAttempt(1, ModelErrorKind.QUOTA_EXCEEDED, "quota exceeded"))
            computer.append(StepEnded(1, 1, StepOutcome.FAILED))
            computer.append(TurnEnded(1, TurnEndReason.FAILED))
            computer.run.phase.value = Phase.Idle
            runCurrent()
            val failed = tasks.view.value
            compose.setContent { MaterialTheme { ChatScreen(failed, actions, actions::openModels) } }

            assertEquals(listOf(TaskOrigin.RUN, false), listOf(failed.origin, failed.displayLost))
            compose.onNodeWithText(text(R.string.model_failed_hint_quota_short)).assertExists()
            compose.onNodeWithText(text(R.string.model_failed_hint_quota)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.chat_computer_hint)).assertExists()
            tasks.send("after the quota is back")
            runCurrent()
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertEquals(listOf("first"), computer.run.followups)
            assertEquals(listOf("after the quota is back"), phone.run.followups)
            assertEquals(TaskId("phone-task"), tasks.view.value.task)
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
}
