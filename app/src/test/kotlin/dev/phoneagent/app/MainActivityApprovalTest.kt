package dev.phoneagent.app

import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Past the card's first 400 ms (phase1 §6), with room for the frames. */
private const val ARMED_AFTER_MS = 500L

/**
 * In the app, allowing the card a task on the main display waits for, or saying a handed-off step
 * is done, moves the app's task to the back, so the task acts on what shows under it; not allowing
 * it leaves the app in front. A card shown again as the app comes back to the front, or out from
 * under something that only paused it, takes no tap in its first moments, as when it first showed:
 * from the moment the page pauses, also for a touch that comes before the card is drawn again.
 * The window is tall enough for the card to show whole, so its buttons are where the taps land
 * without being scrolled into view.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w320dp-h800dp")
class MainActivityApprovalTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
    private val task = FakeTask()
    private val prompt = PromptId("prompt-1")

    @After
    fun cancel() = scope.cancel()

    /** The task, on the main display, waits for the approval of a card, or for a handoff when [handoff]. */
    private fun waiting(handoff: Boolean = false) {
        val tasks = TaskController(scope) { _, _ -> task.started }
        Tasks.install(context, tasks)
        tasks.send("delete the note")
        scheduler.runCurrent()
        if (handoff) {
            task.append(HandoffStarted(prompt, HandoffKind.LOGIN, "sign in to 测试账号", ToolCallId("call-1")))
            task.run.phase.value = Phase.Waiting(WaitReason.HANDOFF, prompt)
        } else {
            val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note")
            task.append(ApprovalAsked(prompt, card, 1000))
            task.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
        }
        scheduler.runCurrent()
    }

    @Test
    fun sayingAHandoffIsDoneMovesTheAppToTheBack() {
        waiting(handoff = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(context.getString(R.string.handoff_did_it)).performClick()
            compose.waitForIdle()
            scenario.onActivity { assertTrue("moved to the back", shadowOf(it).isTaskMovedToBack) }
            assertEquals("not answered before the main display settled", emptyList<Any>(), task.run.answers)
        }
    }

    @Test
    fun allowingMovesTheAppToTheBack() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            compose.onNodeWithText(context.getString(R.string.confirm_approve)).performClick()
            compose.waitForIdle()
            scenario.onActivity { assertTrue("moved to the back", shadowOf(it).isTaskMovedToBack) }
            assertEquals("not answered before the main display settled", emptyList<Any>(), task.run.answers)
        }
    }

    @Test
    fun notAllowingLeavesTheAppInFront() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            compose.onNodeWithText(context.getString(R.string.confirm_reject)).performClick()
            compose.waitForIdle()
            scenario.onActivity { assertFalse("moved to the back", shadowOf(it).isTaskMovedToBack) }
            assertEquals(listOf(prompt to UserReply.Reject), task.run.answers)
        }
    }

    @Test
    fun aCardShownAgainAsTheAppComesBackToTheFrontTakesNoTapAtOnce() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val reject = compose.onNodeWithText(context.getString(R.string.confirm_reject))
            reject.assertIsEnabled()

            // The user went elsewhere (the activity stopped) and comes back.
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeByFrame()
            reject.assertIsNotEnabled()
            reject.performClick()
            compose.mainClock.advanceTimeByFrame()
            assertEquals("answered at once on coming back", emptyList<Any>(), task.run.answers)

            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            reject.assertIsEnabled().performClick()
            compose.mainClock.advanceTimeByFrame()
            assertEquals(listOf(prompt to UserReply.Reject), task.run.answers)
        }
    }

    @Test
    fun aCardShownAgainAfterTheAppWasOnlyPausedTakesNoTapAtOnce() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val reject = compose.onNodeWithText(context.getString(R.string.confirm_reject))
            reject.assertIsEnabled()

            // Something translucent came on top (the activity paused, not stopped) and went away.
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeByFrame()
            reject.assertIsNotEnabled()
            reject.performClick()
            compose.mainClock.advanceTimeByFrame()
            assertEquals("answered at once after a pause", emptyList<Any>(), task.run.answers)

            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            reject.assertIsEnabled().performClick()
            compose.mainClock.advanceTimeByFrame()
            assertEquals(listOf(prompt to UserReply.Reject), task.run.answers)
        }
    }

    @Test
    fun aRawTouchOnTheOpenCardAnswersWithNoFrameInBetween() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val at = centerOf(R.string.confirm_reject)
            val frame = compose.mainClock.currentTime

            scenario.onActivity { tap(it, at) }
            assertEquals("no frame during the touch", frame, compose.mainClock.currentTime)
            assertEquals(listOf(prompt to UserReply.Reject), task.run.answers)
        }
    }

    @Test
    fun aRawTouchAsThePageComesBackBeforeTheCardIsDrawnAgainDoesNotSayNo() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val at = centerOf(R.string.confirm_reject)
            val frame = compose.mainClock.currentTime

            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { tap(it, at) }
            assertEquals("no frame since the pause", frame, compose.mainClock.currentTime)
            assertEquals("answered before the card was drawn again", emptyList<Any>(), task.run.answers)
        }
    }

    @Test
    fun aRawTouchAsThePageComesBackBeforeTheCardIsDrawnAgainDoesNotAllow() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val at = centerOf(R.string.confirm_approve)
            val frame = compose.mainClock.currentTime

            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { tap(it, at) }
            assertEquals("no frame since the pause", frame, compose.mainClock.currentTime)
            scenario.onActivity { assertFalse("moved to the back", shadowOf(it).isTaskMovedToBack) }
            assertEquals(emptyList<Any>(), task.run.answers)

            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val again = centerOf(R.string.confirm_approve)
            scenario.onActivity { tap(it, again) }
            scenario.onActivity { assertTrue("moved to the back", shadowOf(it).isTaskMovedToBack) }
        }
    }

    @Test
    fun aTouchDownAsThePageComesBackIsNoTapEvenIfLiftedAfterTheCoolDown() {
        waiting()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            val at = centerOf(R.string.confirm_reject)
            val frame = compose.mainClock.currentTime

            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            val down = SystemClock.uptimeMillis()
            scenario.onActivity { touch(it, at, MotionEvent.ACTION_DOWN, down) }
            assertEquals("no frame since the pause", frame, compose.mainClock.currentTime)
            compose.mainClock.advanceTimeByFrame()
            reject().assertIsNotEnabled()
            compose.mainClock.advanceTimeBy(ARMED_AFTER_MS)
            reject().assertIsEnabled()
            scenario.onActivity { touch(it, at, MotionEvent.ACTION_UP, down) }
            assertEquals("the touch went down as the page came back", emptyList<Any>(), task.run.answers)
        }
    }

    private fun reject() = compose.onNodeWithText(context.getString(R.string.confirm_reject))

    private fun centerOf(label: Int): Offset =
        compose
            .onNodeWithText(context.getString(label))
            .assertIsEnabled()
            .fetchSemanticsNode()
            .boundsInWindow.center

    /** A touch sent to the activity as the system would, with no frame of the test clock around it. */
    private fun tap(
        activity: MainActivity,
        at: Offset,
    ) {
        val down = SystemClock.uptimeMillis()
        touch(activity, at, MotionEvent.ACTION_DOWN, down)
        touch(activity, at, MotionEvent.ACTION_UP, down)
    }

    private fun touch(
        activity: MainActivity,
        at: Offset,
        action: Int,
        down: Long,
    ) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.x, at.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            activity.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
