package dev.phoneagent.app.ui.chat

import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.task.DisplayPlanner
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Question
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.QuestionAsked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The chat's approval of a card a task on the main display waits for, and its word that a
 * handed-off step is done, go to the task only once the app left the display and another app
 * settled on top there (or the wait's limit passed), so that the task reads that app, not this
 * one, right after the answer. Other answers, and answers of a task on an agent display, go at once
 * and leave the app where it is. Every answer goes to the task whose prompt the chat showed, and to
 * no other task's prompt of the same id. The wait outlives the activity's stop, and its view model.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy, setMain
@RunWith(AndroidJUnit4::class)
class ChatMainReturnTest {
    private val prompt = PromptId("prompt-1")
    private val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note", target = "测试笔记")
    private val timings = ReturnTimings(limitMs = 2_000, quietMs = 300, pollMs = 50)

    /** What the main display shows on top. */
    private var shown: MainFront? = OWN
    private var leaves = 0

    private fun TestScope.returns(): MainDisplayReturn =
        MainDisplayReturn(OWN_PACKAGE, timings, StandardTestDispatcher(testScheduler)) { shown }

    /** The app leaving the display: counted, and moved. */
    private fun leave(): Boolean {
        leaves++
        return true
    }

    /** The chat of [task], waiting in [scope] (the test's background scope unless given). */
    private fun TestScope.chatOf(
        task: FakeTask,
        scope: CoroutineScope = backgroundScope,
    ): ChatViewModel {
        val tasks = TaskController(backgroundScope) { _, _ -> task.started }
        return ChatViewModel(tasks, returns = returns(), scope = scope) {}.also { started(it, task) }
    }

    /** Sends a command to [task] through [chat] and has the task wait for the approval of [card]. */
    private fun TestScope.started(
        chat: ChatViewModel,
        task: FakeTask,
    ) {
        chat.send("delete the note")
        runCurrent()
        task.append(ApprovalAsked(prompt, card, 1000))
        task.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
        runCurrent()
    }

    @Test
    fun anApprovalOnTheMainDisplayGoesOnceAnotherAppSettledOnTopAfterTheAppLeft() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)

            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            runCurrent()
            assertEquals("the app left at once", 1, leaves)
            advanceTimeBy(500)
            assertEquals("no answer while this app is on top", emptyList<Any>(), task.run.answers)
            shown = OTHER
            advanceTimeBy(250)
            assertEquals("no answer before the quiet time passed", emptyList<Any>(), task.run.answers)
            advanceTimeBy(100)
            assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
        }

    @Test
    fun anApprovalGoesAtTheLimitWhileAReadOfTheMainDisplayStillBlocks() =
        runTest {
            val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                val returns =
                    MainDisplayReturn(OWN_PACKAGE, timings, io) {
                        reading.countDown()
                        if (release.await(READ_BOUND_S, TimeUnit.SECONDS)) OTHER else null
                    }
                val task = FakeTask()
                val tasks = TaskController(backgroundScope) { _, _ -> task.started }
                val chat =
                    ChatViewModel(
                        tasks,
                        returns = returns,
                        scope = backgroundScope,
                    ) {}.also { started(it, task) }

                chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
                runCurrent()
                assertTrue("the read began", reading.await(READ_BOUND_S, TimeUnit.SECONDS))
                advanceTimeBy(1_999)
                assertEquals("no answer before the limit", emptyList<Any>(), task.run.answers)
                advanceTimeBy(2)
                assertEquals("the answer went at the limit", listOf(prompt to UserReply.Approve), task.run.answers)
                assertEquals("while the read still blocked", 1L, release.count)
            } finally {
                release.countDown()
                io.close()
            }
        }

    /** Has [task] wait for the handoff [handoff] instead. */
    private fun TestScope.handedOff(
        task: FakeTask,
        handoff: PromptId,
    ) {
        task.append(HandoffStarted(handoff, HandoffKind.LOGIN, "sign in to 测试账号", ToolCallId("call-2")))
        task.run.phase.value = Phase.Waiting(WaitReason.HANDOFF, handoff)
        runCurrent()
    }

    @Test
    fun aHandoffDoneOnTheMainDisplayGoesOnceAnotherAppSettledOnTopAfterTheAppLeft() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)
            val handoff = PromptId("prompt-2")
            handedOff(task, handoff)

            chat.answer(chat.view.value.task, handoff, UserReply.HandoffDone, ::leave)
            runCurrent()
            assertEquals(1, leaves)
            // Read first at 50 ms, so the quiet time passes at 350 ms.
            shown = OTHER
            advanceTimeBy(300)
            assertEquals("no answer before the quiet time passed", emptyList<Any>(), task.run.answers)
            advanceTimeBy(100)
            assertEquals(listOf(handoff to UserReply.HandoffDone), task.run.answers)
        }

    @Test
    fun aHandoffGivenBackGoesAtOnceAndTheAppStays() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)
            val handoff = PromptId("prompt-2")
            handedOff(task, handoff)

            chat.answer(chat.view.value.task, handoff, UserReply.Decline, ::leave)
            assertEquals(listOf(handoff to UserReply.Decline), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun aHandoffDoneToACardGoesAtOnceAndTheAppStays() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)

            // A card takes no "done": the task refuses it, and the app stays.
            chat.answer(chat.view.value.task, prompt, UserReply.HandoffDone, ::leave)
            assertEquals(listOf(prompt to UserReply.HandoffDone), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun anApprovalGoesAtTheLimitWhenThisAppStaysOnTop() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)

            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            advanceTimeBy(1_999)
            assertEquals(emptyList<Any>(), task.run.answers)
            advanceTimeBy(2)
            assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
        }

    @Test
    fun anApprovalGoesAtOnceWhenTheAppDidNotLeave() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)

            chat.answer(chat.view.value.task, prompt, UserReply.Approve) { false }
            runCurrent()
            assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
        }

    @Test
    fun withoutAWayToGiveTheDisplayBackAnApprovalGoesAtOnceAndTheAppStays() =
        runTest {
            val task = FakeTask()
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            val chat = ChatViewModel(tasks, scope = backgroundScope) {}.also { started(it, task) }

            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            runCurrent()
            assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun aRejectionGoesAtOnceAndTheAppStays() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)

            chat.answer(chat.view.value.task, prompt, UserReply.Reject, ::leave)
            assertEquals(listOf(prompt to UserReply.Reject), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun anApprovalOfAPromptTheTaskNoLongerWaitsForGoesAtOnceAndTheAppStays() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)
            val earlier = PromptId("prompt-0")

            chat.answer(chat.view.value.task, earlier, UserReply.Approve, ::leave)
            assertEquals(listOf(earlier to UserReply.Approve), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun anAnswerToAQuestionGoesAtOnceAndTheAppStays() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)
            val question = PromptId("prompt-2")
            task.append(QuestionAsked(question, ToolCallId("call-2"), Question("which note?")))
            task.run.phase.value = Phase.Waiting(WaitReason.USER, question)
            runCurrent()

            // An approval is no answer to a question: the task refuses it, and the app stays.
            chat.answer(chat.view.value.task, question, UserReply.Approve, ::leave)
            assertEquals(listOf(question to UserReply.Approve), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun anApprovalOnAnAgentDisplayGoesAtOnceAndTheAppStays() =
        runTest {
            val source = FakeSource()
            val io = StandardTestDispatcher(testScheduler)
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            val plan = DisplayPlanner(surfaces, io = io).plan(TaskId("t2"))
            assertTrue(plan is SurfacePlan.Agent)
            val task = FakeTask(plan = plan)
            val chat = chatOf(task)

            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
            assertEquals(0, leaves)
        }

    @Test
    fun aSecondTapWhileTheApprovalWaitsDoesNothing() =
        runTest {
            val task = FakeTask()
            val chat = chatOf(task)

            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            runCurrent()
            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            runCurrent()
            shown = OTHER
            advanceTimeBy(1_000)
            assertEquals(1, leaves)
            assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
        }

    @Test
    fun aViewModelMadeAnewDoesNotLeaveAgainForTheApprovalThatWaits() =
        runTest {
            // The activity was destroyed and made again while the approval waited: the process's
            // wait and return are the same, the view model is new.
            val task = FakeTask()
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            val returns = returns()
            val factory =
                viewModelFactory { initializer { ChatViewModel(tasks, returns = returns, scope = backgroundScope) {} } }
            val first = ViewModelStore()
            val second = ViewModelStore()
            try {
                val before = ViewModelProvider.create(first, factory)[ChatViewModel::class]
                started(before, task)
                before.answer(before.view.value.task, prompt, UserReply.Approve, ::leave)
                runCurrent()
                first.clear()
                advanceTimeBy(500)

                val after = ViewModelProvider.create(second, factory)[ChatViewModel::class]
                var leftAgain = 0
                after.answer(after.view.value.task, prompt, UserReply.Approve) {
                    leftAgain++
                    false
                }
                runCurrent()
                assertEquals("the app left once", 0, leftAgain)
                assertEquals("the first wait still waits", emptyList<Any>(), task.run.answers)

                shown = OTHER
                advanceTimeBy(400)
                assertEquals(1, leaves)
                assertEquals(listOf(prompt to UserReply.Approve), task.run.answers)
            } finally {
                first.clear()
                second.clear()
            }
        }

    @Test
    fun anApprovalWhoseWaitIsCancelledDoesNotGo() =
        runTest {
            val task = FakeTask()
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val chat = chatOf(task, scope)

            chat.answer(chat.view.value.task, prompt, UserReply.Approve, ::leave)
            runCurrent()
            scope.cancel()
            shown = OTHER
            advanceTimeBy(3_000)
            assertEquals(1, leaves)
            assertEquals(emptyList<Any>(), task.run.answers)
        }

    @Test
    fun anApprovalGoesAfterTheActivityStoppedOrWasDestroyed() {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        try {
            runTest(main) {
                // Stopped: the app moved to the back, as leaving does.
                val stopped = activityChat(FakeTask()) { controller -> controller.pause().stop() }
                assertEquals(Lifecycle.State.CREATED, stopped.lifecycle)
                shown = OTHER
                advanceTimeBy(1_000)
                assertEquals(listOf(prompt to UserReply.Approve), stopped.task.run.answers)

                // Destroyed for good (the system took the stopped activity back): its view model is
                // cleared, the wait goes on, and the answer goes to the card the user allowed.
                shown = OWN
                val gone = activityChat(FakeTask()) { controller -> controller.pause().stop().destroy() }
                assertEquals(Lifecycle.State.DESTROYED, gone.lifecycle)
                shown = OTHER
                advanceTimeBy(1_000)
                assertEquals(listOf(prompt to UserReply.Approve), gone.task.run.answers)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** A task whose chat lives in an activity's view model (its own scope), as the app's does. */
    private class ActivityChat(
        val task: FakeTask,
        val lifecycle: Lifecycle.State,
    )

    /**
     * Opens an activity, has its chat's task wait for the approval and approves it, leaving with
     * [leaving] done to the activity; the activity's state once that ran.
     */
    private fun TestScope.activityChat(
        task: FakeTask,
        leaving: (org.robolectric.android.controller.ActivityController<ComponentActivity>) -> Unit,
    ): ActivityChat {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val tasks = TaskController(backgroundScope) { _, _ -> task.started }
        val returns = returns()
        val factory =
            viewModelFactory { initializer { ChatViewModel(tasks, returns = returns, scope = backgroundScope) {} } }
        val chat = ViewModelProvider(activity, factory)[ChatViewModel::class.java]
        started(chat, task)
        chat.answer(chat.view.value.task, prompt, UserReply.Approve) {
            leaving(controller)
            true
        }
        runCurrent()
        return ActivityChat(task, activity.lifecycle.currentState)
    }

    private companion object {
        const val OWN_PACKAGE = "dev.phoneagent"

        /** How long a read held up by a test blocks at most, in seconds. */
        const val READ_BOUND_S = 5L
        val OWN = MainFront(window = 3, pkg = OWN_PACKAGE)
        val OTHER = MainFront(window = 7, pkg = "com.example.notes")
    }
}
