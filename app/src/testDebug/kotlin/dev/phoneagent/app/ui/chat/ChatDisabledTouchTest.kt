package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.ApprovalAsked
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Past the card's cool-down phase1 §6 asks for (400 ms): written here, not read from the code under test. */
private const val PAST_SPEC_MS = 430L

/**
 * A touch on either button of a confirmation card that went down while the card was disabled is
 * no tap, though the card was enabled before it was lifted: "don't allow" as "allow"
 * ([ChatPromptsTest] has "allow"), moved on the way or not.
 */
@RunWith(AndroidJUnit4::class)
class ChatDisabledTouchTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prompt = PromptId("prompt-1")
    private val actions = RecordingChatActions()

    @Test
    fun aTouchOnDontAllowThatBeganWhileTheCardWasDisabledIsNoTap() =
        touchBegunDisabled(R.string.confirm_reject, moved = false)

    @Test
    fun aMovingTouchOnDontAllowThatBeganWhileTheCardWasDisabledIsNoTap() =
        touchBegunDisabled(R.string.confirm_reject, moved = true)

    @Test
    fun aMovingTouchOnAllowThatBeganWhileTheCardWasDisabledIsNoTap() =
        touchBegunDisabled(R.string.confirm_approve, moved = true)

    /** A touch on the button [label], down while the card was disabled, [moved] once it was enabled, then lifted. */
    private fun touchBegunDisabled(
        label: Int,
        moved: Boolean,
    ) {
        compose.mainClock.autoAdvance = false
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note")
        val view =
            TaskView(
                chatOf(
                    Phase.Waiting(WaitReason.USER, prompt),
                    null,
                    ApprovalAsked(prompt, card, expiresAt = Long.MAX_VALUE),
                ),
                task = TaskId("task-a"),
            )
        compose.setContent { MaterialTheme { ChatScreen(view, actions, actions::openModels) } }
        val button = compose.onNodeWithText(context.getString(label))

        compose.mainClock.advanceTimeByFrame()
        button.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(PAST_SPEC_MS)
        button.assertIsEnabled()
        if (moved) {
            button.performTouchInput { moveBy(Offset(1f, 1f)) }
            compose.mainClock.advanceTimeByFrame()
        }
        button.performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(emptyList<Any>(), actions.answers)
    }
}
