package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.compose.material3.MaterialTheme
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
import dev.phoneagent.app.adapters.screen.processGestureFlights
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
import dev.phoneagent.core.session.ApprovalAsked
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Past the card's cool-down, so that only a gesture in flight keeps it closed. */
private const val PAST_ARMING_MS = 500L

/** The main display's id. */
private const val MAIN = 0

/** A display other than the main one, as an agent display's id. */
private const val OTHER_DISPLAY = 7

/** The limit of the gestures sent here. */
private const val LIMIT_MS = 5_000L

/**
 * A confirmation card is closed while an accessibility gesture sent to the main display, where the
 * chat shows it, may still be under way: until its answer was seen, or its limit passed; whichever
 * display its task acts on. A gesture sent to another display does not close it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // StandardTestDispatcher's scheduler
@RunWith(AndroidJUnit4::class)
class ChatGestureGuardTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prompt = PromptId("prompt-1")
    private val actions = RecordingChatActions()
    private val clock = StandardTestDispatcher()
    private val flights = GestureFlights(clock)

    private fun allow() = compose.onNodeWithText(context.getString(R.string.confirm_approve))

    /** Shows a card waiting, of a task on the main display or not, past its cool-down; on [gestures] when given. */
    private fun show(
        onMain: Boolean,
        gestures: GestureFlights? = flights,
    ) {
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note")
        val view =
            TaskView(
                chatOf(
                    Phase.Waiting(WaitReason.USER, prompt),
                    null,
                    ApprovalAsked(prompt, card, expiresAt = Long.MAX_VALUE),
                ),
                mainDisplay = if (onMain) SurfacePlan.Main(reason = null) else null,
                task = TaskId("task-a"),
            )
        compose.setContent {
            MaterialTheme {
                if (gestures == null) {
                    ChatScreen(view, actions, actions::openModels)
                } else {
                    ChatScreen(view, actions, actions::openModels, gestures = gestures)
                }
            }
        }
        compose.mainClock.advanceTimeBy(PAST_ARMING_MS)
        compose.waitForIdle()
    }

    @Test
    fun aMainDisplayCardIsClosedWhileAGestureIsInFlightThereAndOpensWithItsAnswer() {
        show(onMain = true)
        allow().assertIsEnabled()

        val flight = flights.begin(MAIN, limitMs = LIMIT_MS)
        compose.waitForIdle()
        allow().assertIsNotEnabled()
        allow().performClick()
        assertEquals("no answer while it is in flight", emptyList<Any>(), actions.answers)

        flight.end()
        compose.waitForIdle()
        allow().assertIsEnabled()
        allow().performClick()
        assertEquals(listOf(prompt to UserReply.Approve), actions.answers)
    }

    @Test
    fun aGestureWhoseAnswerNeverCameKeepsTheCardClosedUntilItsLimit() {
        show(onMain = true)
        flights.begin(MAIN, limitMs = LIMIT_MS)
        compose.waitForIdle()

        clock.scheduler.advanceTimeBy(LIMIT_MS - 1)
        clock.scheduler.runCurrent()
        compose.waitForIdle()
        allow().assertIsNotEnabled()
        clock.scheduler.advanceTimeBy(2)
        clock.scheduler.runCurrent()
        compose.waitForIdle()
        allow().assertIsEnabled()
    }

    @Test
    fun theAppsChatScreenLooksAtTheGesturesTheProcessSends() {
        val flight = processGestureFlights.begin(MAIN, limitMs = LIMIT_MS)
        try {
            show(onMain = true, gestures = null)
            allow().assertIsNotEnabled()
        } finally {
            flight.end()
        }
        compose.waitForIdle()
        allow().assertIsEnabled()
    }

    @Test
    fun aGestureOnTheMainDisplayClosesTheCardOfATaskOnAnAgentDisplayToo() {
        // The chat shows every card on the main display, a task's elsewhere included: a gesture
        // still under way there (a main-display call stopped before) could land on it.
        val flight = flights.begin(MAIN, limitMs = LIMIT_MS)
        show(onMain = false)
        allow().assertIsNotEnabled()
        allow().performClick()
        assertEquals("no answer while it is in flight", emptyList<Any>(), actions.answers)

        flight.end()
        compose.waitForIdle()
        allow().assertIsEnabled()
        allow().performClick()
        assertEquals(listOf(prompt to UserReply.Approve), actions.answers)
    }

    @Test
    fun aGestureOnAnotherDisplayDoesNotCloseTheCard() {
        show(onMain = true)
        val flight = flights.begin(OTHER_DISPLAY, limitMs = LIMIT_MS)
        compose.waitForIdle()
        allow().assertIsEnabled()
        allow().performClick()
        assertEquals(listOf(prompt to UserReply.Approve), actions.answers)
        flight.end()
    }

    @Test
    fun aTouchIsNotTakenOnceAGestureWasSentEvenBeforeTheCardShowsIt() {
        compose.mainClock.autoAdvance = false
        show(onMain = true)
        allow().assertIsEnabled()

        // No frame between the gesture sent and the touch: the card still shows open. A touch that
        // goes down then is no tap, even when the gesture's answer is seen before it is lifted.
        val frame = compose.mainClock.currentTime
        val before = flights.begin(MAIN, limitMs = LIMIT_MS)
        allow().performTouchInput { down(center) }
        before.end()
        allow().performTouchInput { up() }
        assertEquals("no frame during the touch", frame, compose.mainClock.currentTime)
        assertEquals("a touch down once a gesture was sent", emptyList<Any>(), actions.answers)
        allow().performTouchInput { down(center) }
        allow().performTouchInput { up() }
        assertEquals("a touch with no gesture sent", listOf(prompt to UserReply.Approve), actions.answers)
        compose.mainClock.advanceTimeByFrame()
        allow().assertIsEnabled()

        // Down with no gesture in flight, one sent before it is lifted: the tap is not taken either.
        allow().performTouchInput { down(center) }
        val during = flights.begin(MAIN, limitMs = LIMIT_MS)
        try {
            allow().performTouchInput { up() }
            assertEquals("a tap lifted once a gesture was sent", listOf(prompt to UserReply.Approve), actions.answers)
        } finally {
            during.end()
        }
    }

    @Test
    fun aMainDisplayCardShownWhileAGestureIsInFlightStartsClosed() {
        val flight = flights.begin(MAIN, limitMs = LIMIT_MS)
        show(onMain = true)
        allow().assertIsNotEnabled()
        flight.end()
        compose.waitForIdle()
        allow().assertIsEnabled()
    }
}
