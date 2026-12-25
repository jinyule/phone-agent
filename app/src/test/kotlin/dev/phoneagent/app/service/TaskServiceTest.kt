package dev.phoneagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.StartAsk
import dev.phoneagent.app.task.StartCancelledException
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.StartQuestions
import dev.phoneagent.app.task.StartTopic
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskStatus
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.ApprovalDecided
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager

/** The foreground service that keeps a task with work running, and lets go once it has none. */
@RunWith(AndroidJUnit4::class)
class TaskServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = FakeTask()
    private val tasks =
        TaskController(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) { _, _ -> task.started }

    @Before
    fun install() {
        Tasks.install(context, tasks)
    }

    @Test
    fun theLockOutlastsTheLongestModelRequestAndRetryWait() {
        // A request records nothing until it ends: the lease covers the longest request after the
        // longest wait before a retry, both from the last record (request/retry or the step's start).
        val longest = LoopConfig.MAX_MODEL_REQUEST_DEADLINE_MS + RetryInterceptor.DEFAULT_MAX_RETRY_AFTER_MS
        assertTrue("$longest ms > ${TaskService.WAKE_MS} ms", TaskService.WAKE_MS >= longest)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun started(intent: Intent = Intent(context, TaskService::class.java)): ServiceController<TaskService> =
        Robolectric
            .buildService(TaskService::class.java, intent)
            .create()
            .startCommand(0, 1)
            .also { idle() }

    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun shown(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(NotificationIds.TASK)

    private fun failureNotice(): Notification? =
        shadowOf(
            context.getSystemService(NotificationManager::class.java),
        ).getNotification(NotificationIds.MODEL_FAILURE)

    private val prompt = PromptId("prompt-1")

    private fun reply(text: String) =
        AssistantMessage(1, ProviderId("p"), ModelId("m"), listOf(Part.Text(text)), StopReason.END_TURN)

    private fun finishTurn() {
        task.append(TurnStarted(1))
        task.append(command("a"))
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()
    }

    @Test
    fun aTaskWithWorkRunsInTheForegroundHoldingAWakeLockUntilItHasNone() {
        tasks.send("a")
        idle()
        val service = started().get()
        val shadow = shadowOf(service)

        val foreground = checkNotNull(shadow.lastForegroundNotification) { "not in the foreground" }
        assertEquals(context.getString(R.string.task_running), foreground.text())
        assertEquals(listOf(context.getString(R.string.task_stop)), foreground.actions.map { it.title.toString() })
        val wake = ShadowPowerManager.getLatestWakeLock()
        assertTrue(wake.isHeld)
        assertFalse(shadow.isStoppedBySelf)

        task.run.phase.value = Phase.Waiting(WaitReason.USER, PromptId("prompt-1"))
        idle()
        assertEquals(context.getString(R.string.task_waiting_user), shown()?.text())
        task.run.phase.value = Phase.Waiting(WaitReason.HANDOFF, PromptId("prompt-1"))
        idle()
        assertEquals(context.getString(R.string.task_waiting_handoff), shown()?.text())

        finishTurn()
        assertTrue(shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        assertFalse(wake.isHeld)
    }

    @Test
    fun theNotificationSaysTheTaskWaitsForTheUserWhileItsStartAsks() {
        val questions = StartQuestions()
        val ask = StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL))
        val asking =
            TaskController(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), questions) { _, _ ->
                if (questions.ask(ask) == StartOption.CANCEL) throw StartCancelledException()
                task.started
            }
        Tasks.install(context, asking)
        asking.send("a")
        idle()
        started()
        val whileAsked = shown()?.text()

        asking.answerStart(1, StartOption.CONTINUE)
        idle()

        assertEquals(context.getString(R.string.task_waiting_user), whileAsked)
        assertEquals("answered, it works", context.getString(R.string.task_running), shown()?.text())
    }

    @Test
    fun theNotificationIsPostedAgainOnlyWhenItsTextChanges() {
        tasks.send("a")
        idle()
        started()
        // Every notification posted, by identity: each post builds a new one.
        val posts = mutableListOf<Notification>()

        fun change(step: () -> Unit) {
            step()
            idle()
            shown()?.let { latest -> if (posts.none { it === latest }) posts += latest }
        }
        change {}
        val atStart = posts.size

        change { task.run.phase.value = Phase.Running(1, 1) }
        change { task.append(TurnStarted(1)) }
        change { task.append(command("a")) }
        change { task.append(reply("looking")) }
        change { task.append(reply("still looking")) }
        assertEquals("records that leave the text alone post nothing", atStart, posts.size)

        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.SPEND, "pay")
        change { task.append(ApprovalAsked(prompt, card, 100)) }
        change { task.run.phase.value = Phase.Waiting(WaitReason.USER, prompt) }
        assertEquals("the question is posted once", atStart + 1, posts.size)
        assertEquals(context.getString(R.string.task_waiting_user), posts.last().text())

        change { task.run.phase.value = Phase.Running(1, 2) }
        change { task.append(reply("paid")) }
        assertEquals(atStart + 2, posts.size)
        assertEquals(context.getString(R.string.task_running), posts.last().text())
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun aRetryUpdatesTheNotificationOnceOnTheWayInAndOnceOnTheWayOut() {
        tasks.send("a")
        idle()
        started()
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("a"))
        task.append(AssistantAttempt(1, ModelErrorKind.NETWORK, "provider's error"))
        task.append(RequestRetry(2, 0, ModelErrorKind.NETWORK))
        idle()
        val retry = shown()
        assertEquals(context.getString(R.string.chat_model_retrying), retry?.text())

        task.append(RequestRetry(2, 0, ModelErrorKind.NETWORK))
        idle()
        assertSame("unchanged retry text was posted again", retry, shown())

        task.append(reply("done"))
        idle()
        val working = shown()
        assertNotSame(retry, working)
        assertEquals(context.getString(R.string.task_running), working?.text())
        task.append(reply("still done"))
        idle()
        assertSame("unchanged working text was posted again", working, shown())
    }

    @Test
    fun aFailedTurnLeavesADismissibleKindNoticeAfterTheServiceStops() {
        tasks.send("a")
        idle()
        val service = started()
        val open = shadowOf(service.get()).lastForegroundNotification.contentIntent
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("a"))
        idle()
        val diagnostic = ErrorDiagnostic(401, ErrorDiagnostic.BodyShape.ERROR_OBJECT, requestId = "fake-request-id")
        task.append(AssistantAttempt(1, ModelErrorKind.AUTH, "provider details", diagnostic = diagnostic))
        task.run.phase.value = Phase.Idle
        idle()
        task.append(TurnEnded(1, TurnEndReason.FAILED, "more provider details"))
        idle()

        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(context.getString(R.string.kind_auth), failureNotice()?.text())
        val failure = checkNotNull(failureNotice())
        assertEquals(context.getString(R.string.chat_model_failed), failure.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(open, failure.contentIntent)
        assertEquals(300_000L, failure.timeoutAfter)
        assertEquals(Notification.VISIBILITY_PRIVATE, failure.visibility)
        assertTrue(failure.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertFalse(failure.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(failure.actions.isNullOrEmpty())
        service.destroy()
        assertSame(failure, failureNotice())

        tasks.newTask()
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        assertNull(failureNotice())
    }

    @Test
    fun theNotificationsStopActionStopsTheRun() {
        tasks.send("a")
        idle()
        started()
        started(Intent(context, TaskService::class.java).setAction(TaskService.ACTION_STOP))
        assertEquals(listOf(StopCause.USER), task.run.stops)
    }

    @Test
    fun destroyedWhileTheTaskHasWorkStopsTheRunAsAShutdown() {
        tasks.send("a")
        idle()
        started().destroy()
        assertEquals(listOf(StopCause.SHUTDOWN), task.run.stops)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun anInstanceThatStoppedItselfStopsNothingWhenDestroyedAfterTheNextWorkBegan() {
        tasks.send("a")
        idle()
        val old = started()
        finishTurn()
        assertTrue(shadowOf(old.get()).isStoppedBySelf)
        tasks.send("b")
        idle()
        assertTrue("the next command is work", tasks.view.value.busy)
        old.destroy()
        assertEquals(emptyList<StopCause>(), task.run.stops)
    }

    @Test
    fun startedWithoutWorkItStopsAtOnceAndStopsNothing() {
        tasks.send("a")
        idle()
        finishTurn()
        val controller = started()
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
        assertEquals(emptyList<StopCause>(), task.run.stops)
    }

    /**
     * [start] meets a task that has no work, so the instance stops itself on the first change it
     * sees; the next command then begins before the system destroys it. It does not follow that
     * work: no wake lock, and its destruction stops nothing.
     */
    private fun stoppedAtOnceFollowsNoLaterWork(start: Intent) {
        tasks.send("a")
        idle()
        finishTurn()
        val old = started(start)
        assertTrue("stopped itself at once", shadowOf(old.get()).isStoppedBySelf)
        val stopsBefore = task.run.stops.toList()

        tasks.send("b")
        idle()
        assertTrue("the next command is work", tasks.view.value.busy)
        assertFalse("no wake lock for work it does not hold", ShadowPowerManager.getLatestWakeLock().isHeld)
        old.destroy()
        assertEquals(stopsBefore, task.run.stops)
    }

    @Test
    fun anInstanceStartedWithoutWorkFollowsNoLaterWorkAndStopsNothingWhenDestroyed() =
        stoppedAtOnceFollowsNoLaterWork(Intent(context, TaskService::class.java))

    @Test
    fun aStopStartOnATaskWithoutWorkFollowsNoLaterWorkAndStopsNothingWhenDestroyed() =
        stoppedAtOnceFollowsNoLaterWork(Intent(context, TaskService::class.java).setAction(TaskService.ACTION_STOP))

    /**
     * The instance stopped itself, after the task's work ended ([sawWork]) or at its first look
     * (none yet); the next command's start reaching the same instance follows that work.
     */
    private fun followsTheNextWorkWhenStartedAgain(sawWork: Boolean) {
        tasks.send("a")
        idle()
        if (!sawWork) finishTurn()
        val service = started()
        if (sawWork) finishTurn()
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        tasks.send("b")
        idle()

        service.startCommand(0, 2)
        idle()
        assertTrue("it keeps the CPU up for the work", ShadowPowerManager.getLatestWakeLock().isHeld)
        service.destroy()
        assertEquals("it holds the work it follows", listOf(StopCause.SHUTDOWN), task.run.stops)
    }

    @Test
    fun theComputersTaskThatTookTheSlotIsNotItsToKeepOrStop() {
        val server = FakeExternal()
        val computer = FakeTask(id = TaskId("test-computer"))
        tasks.serve(server)
        tasks.send("a")
        idle()
        val controller = started()
        finishTurn()
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertTrue(runBlocking { tasks.claimForClient(TaskId("test-computer"), computer) })
        server.latest.value = computer.run
        computer.run.phase.value = Phase.Running(1, 1)
        server.working.value = true
        idle()
        assertTrue("the computer's task works", tasks.view.value.busy)
        assertFalse("no lock held for it", ShadowPowerManager.getLatestWakeLock().isHeld)
        controller.destroy()
        idle()
        assertEquals("not paused by the phone's service", 0, server.pauses)
    }

    @Test
    fun anInstanceThatStoppedItselfFollowsTheNextWorkWhenStartedAgain() =
        followsTheNextWorkWhenStartedAgain(sawWork = true)

    @Test
    fun anInstanceThatStoppedAtItsFirstLookFollowsTheNextWorkWhenStartedAgain() =
        followsTheNextWorkWhenStartedAgain(sawWork = false)

    @Test
    fun theNotificationSaysWhenTheCardItWaitsOnCannotBeCheckedAndOnlyThen() {
        tasks.send("a")
        idle()
        started()
        task.append(TurnStarted(1))
        task.append(command("a"))
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.OUTWARD, "send")
        task.append(ApprovalAsked(prompt, card.copy(unverifiable = true), 1000))
        task.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
        idle()
        assertEquals(context.getString(R.string.task_waiting_unverifiable), shown()?.text())

        val next = PromptId("prompt-2")
        task.append(ApprovalAsked(next, card, 1000))
        task.append(ApprovalDecided(prompt, ConfirmResult.APPROVED))
        task.run.phase.value = Phase.Waiting(WaitReason.USER, next)
        idle()
        assertEquals(context.getString(R.string.task_waiting_user), shown()?.text())
    }

    @Test
    fun theNotificationSaysWhatTheTaskWaitsFor() {
        val expected =
            mapOf(
                TaskStatus.IDLE to R.string.task_running,
                TaskStatus.STARTING to R.string.task_running,
                TaskStatus.WORKING to R.string.task_running,
                TaskStatus.WAITING_ANSWER to R.string.task_waiting_user,
                TaskStatus.WAITING_HANDOFF to R.string.task_waiting_handoff,
                TaskStatus.WAITING_UNLOCK to R.string.task_waiting_lock,
            )
        assertEquals(expected, TaskStatus.entries.associateWith { TaskService.textOf(it) })
    }
}
