package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adapters.screen.GestureFlights
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Past the card's cool-down. */
private const val PAST_ARMING_MS = 500L

/**
 * A touch belongs to the card it began on: once another task's card of the same prompt id takes
 * that card's place, the touch answers neither, and only a touch begun on the new card answers it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // StandardTestDispatcher's scheduler
@RunWith(AndroidJUnit4::class)
class ChatCardTouchTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prompt = PromptId("prompt-1")
    private val actions = RecordingChatActions()
    private val flights = GestureFlights(StandardTestDispatcher())

    private fun text(id: Int): String = context.getString(id)

    /** [task]'s card for [action], of a task on the main display. */
    private fun card(
        task: String,
        action: String,
    ) = TaskView(
        chatOf(
            Phase.Waiting(WaitReason.USER, prompt),
            null,
            ApprovalAsked(prompt, ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, action), Long.MAX_VALUE),
        ),
        mainDisplay = SurfacePlan.Main(reason = null),
        task = TaskId(task),
    )

    /** [task]'s step to do by hand, of a task on the main display. */
    private fun handoff(
        task: String,
        reason: String,
    ) = TaskView(
        chatOf(
            Phase.Waiting(WaitReason.HANDOFF, prompt),
            null,
            HandoffStarted(prompt, HandoffKind.LOGIN, reason, ToolCallId("call-1")),
        ),
        mainDisplay = SurfacePlan.Main(reason = null),
        task = TaskId(task),
    )

    @Test
    fun aTouchOnOneCardCannotApproveTheCardThatTookItsPlace() {
        compose.mainClock.autoAdvance = false
        var shown by mutableStateOf(card("task-a", "remove draft A"))
        compose.setContent { MaterialTheme { ChatScreen(shown, actions, actions::openModels, gestures = flights) } }
        compose.mainClock.advanceTimeBy(PAST_ARMING_MS)
        val allow = compose.onNodeWithText(text(R.string.confirm_approve))
        allow.assertIsEnabled().performTouchInput { down(center) }

        shown = card("task-b", "remove draft B")
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        allow.assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(PAST_ARMING_MS)
        allow.assertIsEnabled().performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("a touch begun on the card before answers neither", emptyList<Any>(), actions.answers)

        allow.performClick()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(listOf(prompt to UserReply.Approve), actions.answers)
        assertEquals(listOf(TaskId("task-b")), actions.answeredTasks)
    }

    @Test
    fun aTouchOnOneHandoffCannotFinishTheHandoffThatTookItsPlace() {
        compose.mainClock.autoAdvance = false
        var shown by mutableStateOf(handoff("task-a", "finish step A"))
        compose.setContent { MaterialTheme { ChatScreen(shown, actions, actions::openModels, gestures = flights) } }
        compose.mainClock.advanceTimeByFrame()
        val done = compose.onNodeWithText(text(R.string.handoff_did_it))
        done.performTouchInput { down(center) }

        shown = handoff("task-b", "finish step B")
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        done.performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("a touch begun on the step before finishes neither", emptyList<Any>(), actions.answers)

        done.performClick()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(listOf(prompt to UserReply.HandoffDone), actions.answers)
        assertEquals(listOf(TaskId("task-b")), actions.answeredTasks)
    }
}
