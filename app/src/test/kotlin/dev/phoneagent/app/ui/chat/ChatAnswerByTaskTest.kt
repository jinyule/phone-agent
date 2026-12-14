package dev.phoneagent.app.ui.chat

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
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An answer goes to the prompt of the task whose prompt the chat showed, never to another task's
 * prompt of the same id (prompt ids count anew in each task): not after the wait for the main
 * display, which another task may have taken meanwhile, nor at once.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy
@RunWith(AndroidJUnit4::class)
class ChatAnswerByTaskTest {
    private val prompt = PromptId("prompt-2")
    private val seen = ConfirmCard(ToolCallId("call-1"), ConfirmReason.DELETE, "delete the note", target = "测试笔记")
    private val unseen = ConfirmCard(ToolCallId("call-1"), ConfirmReason.SPEND, "pay", target = "测试收款方")

    /** What the main display shows on top; each read is counted. */
    private var shown: MainFront? = OWN
    private var reads = 0
    private var leaves = 0

    private fun leave(): Boolean {
        leaves++
        return true
    }

    /** Task A, then task B, both on [plan], through one chat that gives the display back. */
    private class Rig(
        val a: FakeTask,
        val b: FakeTask,
        val tasks: TaskController,
        val chat: ChatViewModel,
    )

    /** The rig; its answers wait on [waits] when given, apart from the test's clock, else on it. */
    private fun TestScope.rig(
        plan: SurfacePlan = SurfacePlan.Main(reason = null),
        waits: TestCoroutineScheduler? = null,
    ): Rig {
        val a = FakeTask(plan = plan, id = TaskId("task-a"))
        val b = FakeTask(plan = plan, id = TaskId("task-b"))
        val next = ArrayDeque(listOf(a, b))
        val tasks = TaskController(backgroundScope) { _, _ -> next.removeFirst().started }
        val clock = StandardTestDispatcher(waits ?: testScheduler)
        val returns =
            MainDisplayReturn(OWN_PACKAGE, ReturnTimings(), clock) {
                reads++
                shown
            }
        val scope = if (waits == null) backgroundScope else CoroutineScope(clock + backgroundScope.coroutineContext.job)
        val chat = ChatViewModel(tasks, returns = returns, scope = scope) {}
        chat.send("delete the note")
        runCurrent()
        return Rig(a, b, tasks, chat)
    }

    /** Has [task] wait for [asked], a prompt of id [prompt]. */
    private fun TestScope.waits(
        task: FakeTask,
        asked: SessionEvent,
        reason: WaitReason = WaitReason.USER,
    ) {
        task.append(asked)
        task.run.phase.value = Phase.Waiting(reason, prompt)
        runCurrent()
    }

    /** Task A stops and is forgotten; task B starts and waits for [asked], a prompt of the same id. */
    private fun TestScope.replaced(
        rig: Rig,
        asked: SessionEvent,
        reason: WaitReason = WaitReason.USER,
    ) {
        rig.tasks.stop()
        runCurrent()
        rig.a.run.phase.value = Phase.Stopped(StopCause.USER)
        runCurrent()
        rig.tasks.newTask()
        runCurrent()
        rig.chat.send("pay")
        runCurrent()
        waits(rig.b, asked, reason)
        assertEquals(TaskId("task-b"), rig.chat.view.value.task)
    }

    @Test
    fun anApprovalThatWaitsForTheDisplayDoesNotReachAnotherTasksPromptOfTheSameId() =
        runTest {
            val rig = rig()
            waits(rig.a, ApprovalAsked(prompt, seen, 1000))
            val a = rig.chat.view.value.task

            rig.chat.answer(a, prompt, UserReply.Approve, ::leave)
            runCurrent()
            assertEquals(1, leaves)
            advanceTimeBy(500)
            replaced(rig, ApprovalAsked(prompt, unseen, 1000))
            shown = OTHER
            advanceTimeBy(1_000)

            assertEquals("task A, which the user allowed, is gone", emptyList<Any>(), rig.a.run.answers)
            assertEquals("task B, whose card the user never allowed", emptyList<Any>(), rig.b.run.answers)

            // B's own card, allowed, waits anew and goes to B: the wait for A's is not in its way.
            shown = OWN
            rig.chat.answer(TaskId("task-b"), prompt, UserReply.Approve, ::leave)
            runCurrent()
            assertEquals(2, leaves)
            shown = OTHER
            advanceTimeBy(1_000)
            assertEquals(listOf(prompt to UserReply.Approve), rig.b.run.answers)
        }

    @Test
    fun aWaitThatSeesOnlyAnotherTasksPromptOfTheSameIdGivesItNothing() =
        runTest {
            // The wait runs on its own clock: it sees the chat only once task B already waits for a
            // prompt of the id it waits for, none of the views in between.
            val waits = TestCoroutineScheduler()
            val rig = rig(waits = waits)
            waits(rig.a, ApprovalAsked(prompt, seen, 1000))

            rig.chat.answer(rig.chat.view.value.task, prompt, UserReply.Approve, ::leave)
            waits.runCurrent()
            assertEquals(1, leaves)
            replaced(rig, ApprovalAsked(prompt, unseen, 1000))
            val readsBefore = reads
            shown = OTHER
            waits.advanceTimeBy(1_000)
            waits.runCurrent()
            runCurrent()

            assertEquals("task B, whose card the user never allowed", emptyList<Any>(), rig.b.run.answers)
            assertEquals(emptyList<Any>(), rig.a.run.answers)
            assertEquals("the wait ended once it saw A's card gone, reading no more", readsBefore, reads)
        }

    @Test
    fun aHandoffDoneThatWaitsForTheDisplayDoesNotReachAnotherTasksPromptOfTheSameId() =
        runTest {
            val rig = rig()
            val handoff = HandoffStarted(prompt, HandoffKind.LOGIN, "sign in to 测试账号", ToolCallId("call-1"))
            waits(rig.a, handoff, WaitReason.HANDOFF)

            rig.chat.answer(rig.chat.view.value.task, prompt, UserReply.HandoffDone, ::leave)
            runCurrent()
            assertEquals(1, leaves)
            replaced(rig, handoff, WaitReason.HANDOFF)
            shown = OTHER
            advanceTimeBy(1_000)

            assertEquals(emptyList<Any>(), rig.a.run.answers)
            assertEquals(emptyList<Any>(), rig.b.run.answers)
        }

    @Test
    fun anAnswerGivenAtOnceGoesOnlyToTheTaskWhosePromptWasShown() =
        runTest {
            val rig = rig()
            waits(rig.a, ApprovalAsked(prompt, seen, 1000))
            val a = rig.chat.view.value.task
            replaced(rig, ApprovalAsked(prompt, unseen, 1000))

            // Tapped on A's card as it was shown, handled once B took its place.
            rig.chat.answer(a, prompt, UserReply.Reject, ::leave)
            runCurrent()
            assertEquals(emptyList<Any>(), rig.b.run.answers)
            assertEquals(0, leaves)
            // B's own, at once.
            rig.chat.answer(TaskId("task-b"), prompt, UserReply.Reject, ::leave)
            assertEquals(listOf(prompt to UserReply.Reject), rig.b.run.answers)
        }

    @Test
    fun anApprovalOfACardNoLongerShownLeavesTheAppWhereItIs() =
        runTest {
            val rig = rig()
            waits(rig.a, ApprovalAsked(prompt, seen, 1000))
            val a = rig.chat.view.value.task
            replaced(rig, ApprovalAsked(prompt, unseen, 1000))

            // Allowed on A's card as it was shown, handled once B's card of the same id took its place.
            rig.chat.answer(a, prompt, UserReply.Approve, ::leave)
            runCurrent()
            shown = OTHER
            advanceTimeBy(1_000)
            assertEquals("the card allowed is not the one shown: the app stays", 0, leaves)
            assertEquals(emptyList<Any>(), rig.b.run.answers)
        }

    @Test
    fun anApprovalOfATaskOnAnAgentDisplayGoesOnlyToTheTaskWhosePromptWasShown() =
        runTest {
            val source = FakeSource()
            val io = StandardTestDispatcher(testScheduler)
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            source.connect(FakeHelperCore(pid = 100))
            runCurrent()
            val plan = DisplayPlanner(surfaces, io = io).plan(TaskId("t2"))
            assertTrue(plan is SurfacePlan.Agent)
            val rig = rig(plan)
            waits(rig.a, ApprovalAsked(prompt, seen, 1000))
            val a = rig.chat.view.value.task
            replaced(rig, ApprovalAsked(prompt, unseen, 1000))

            rig.chat.answer(a, prompt, UserReply.Approve, ::leave)
            runCurrent()
            assertEquals(emptyList<Any>(), rig.b.run.answers)
            assertEquals(0, leaves)
        }

    private companion object {
        const val OWN_PACKAGE = "dev.phoneagent"
        val OWN = MainFront(window = 3, pkg = OWN_PACKAGE)
        val OTHER = MainFront(window = 7, pkg = "com.example.notes")
    }
}
