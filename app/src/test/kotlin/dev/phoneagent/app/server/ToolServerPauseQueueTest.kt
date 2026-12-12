package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskSession
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.protocol.ClientAnswer
import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * The user pausing the computer from the server's notification while one of the computer's tool
 * calls holds its tasks' lock and another waits for it: the pause counts as soon as it is asked
 * for, so the call that waited opens no task and is not queued in the one open, and no call takes
 * the phone's slot once the pause is asked for; the call holding the lock past taking the slot
 * goes on, and the pause then ends its task. Allowed again, the computer's calls open a task as
 * usual.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerPauseQueueTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val first = FakeTask(id = TaskId("test-first"))
    private val next = FakeTask(id = TaskId("test-next"))
    private var openings = 0
    private val controller = TaskController(scope) { _, _ -> if (openings++ == 0) first.started else next.started }
    private var served: ServerTasks? = null
    private var claims = 0

    /** The slot as the server sees it, counting the computer's tool tasks that took it. */
    private val slot =
        object : SharedTaskSlot by controller {
            override fun serve(
                tasks: ExternalTasks?,
                computer: Any?,
            ): Job? {
                served = tasks as? ServerTasks
                return controller.serve(tasks, computer)
            }

            override suspend fun claimForClient(
                task: TaskId,
                shown: TaskSession,
            ): Boolean = controller.claimForClient(task, shown).also { if (it) claims++ }
        }

    /** The launcher's openings, each told as it is asked; held by [holding] when set. */
    private var launches = 0
    private var holding: Holding? = null
    private var service: ServiceController<ToolServerService>? = null

    /** Holds the first opening, with the tasks' lock, [beforeTheSlot] the app's launcher looks at it or after. */
    private class Holding(
        val beforeTheSlot: Boolean,
        val opensNothing: Boolean = false,
    ) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private val parts =
        FakeParts { app ->
            object : ClientLauncher by app {
                override suspend fun launch(model: ChatModel): ClientLaunch? {
                    val held = holding?.takeIf { ++launches == 1 } ?: return app.launch(model)
                    return when {
                        held.opensNothing -> held.hold { null }
                        held.beforeTheSlot -> held.hold { app.launch(model) }
                        else -> app.launch(model).let { taken -> held.hold { taken } }
                    }
                }
            }
        }

    private suspend fun <T> Holding.hold(then: suspend () -> T): T {
        entered.complete(Unit)
        release.await()
        return then()
    }

    private val hub = ToolServerHub(context, store, slot, Dispatchers.Main.immediate, Dispatchers.Main.immediate, parts)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun end() {
        holding?.release?.complete(Unit)
        first.run.phase.value = Phase.Stopped(StopCause.USER)
        next.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        service?.destroy()
        idle()
        scope.cancel()
    }

    private fun paused(): Boolean = (hub.state.value as? ServerState.Listening)?.paused == true

    private fun listening(): ToolServerService {
        store.save(ToolServerSettings(enabled = true))
        store.pair(digestOf(TOKEN))
        ToolServerHub.install(context, hub)
        Tasks.install(context, controller)
        val started =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
        service = started
        idle()
        assertEquals(ServerState.Listening(FAKE_PORT, paused = false), hub.state.value)
        return started.get()
    }

    private fun notificationAction(title: Int): Intent {
        val notification =
            shadowOf(
                context.getSystemService(NotificationManager::class.java),
            ).getNotification(NotificationIds.TOOL_SERVER)
        val button = notification.actions.single { it.title.toString() == context.getString(title) }
        return shadowOf(button.actionIntent).savedIntent
    }

    private fun notification(): Notification =
        shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(NotificationIds.TOOL_SERVER)

    /** Submits call [id] as a client does, without waiting for the tasks' lock here. */
    private fun submitted(id: Long): Deferred<ClientCall> {
        val tasks = requireNotNull(served).tasks
        return scope.async(
            start = CoroutineStart.UNDISPATCHED,
        ) { withTimeout(TIMEOUT_MS) { tasks.submit(observeCall(id)) } }
    }

    /** [call]'s answer, the main looper running meanwhile. */
    private fun answerOf(call: Deferred<ClientCall>): ClientAnswer {
        awaitUntil("submitted") { call.isCompleted }
        val handle = runBlocking { withTimeout(TIMEOUT_MS) { call.await() } }
        val answer = scope.async { withTimeout(TIMEOUT_MS) { handle.answer() } }
        awaitUntil("answered") { answer.isCompleted }
        return runBlocking { withTimeout(TIMEOUT_MS) { answer.await() } }
    }

    private fun ClientAnswer.text(): String =
        (this as ClientAnswer.Result).result.content.joinToString("") { (it as ContentBlock.Text).text }

    private val pausedText get() = requireNotNull(served).tasks.texts.paused

    /** The server's notification once paused, with nothing of the computer's left to stop. */
    private fun assertPausedNotification() {
        assertEquals(
            context.getString(R.string.toolserver_paused, FAKE_PORT),
            notification().extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(
            listOf(context.getString(R.string.toolserver_allow), context.getString(R.string.toolserver_turn_off)),
            notification().actions.map { it.title.toString() },
        )
    }

    @Test
    fun aToolCallWaitingForTheLockAsThePauseIsAskedForTakesNoSlotAndOneAllowedAgainDoes() {
        val service = listening()
        val held = Holding(beforeTheSlot = true, opensNothing = true).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)
        val waiting = submitted(2)
        assertFalse(waiting.isCompleted)

        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        val running = requireNotNull(served)
        assertEquals(1L, running.pauseRequests)
        assertTrue(running.paused)
        val taskRun = scope.async { withTimeout(TIMEOUT_MS) { controller.run("open settings", TaskOptions()) } }
        awaitUntil("task_run answered while the pause waits") { taskRun.isCompleted }
        assertEquals(RunStart.Busy, runBlocking { taskRun.await() })

        held.release.complete(Unit)
        awaitUntil(
            "both calls and the pause crossed the lock",
        ) { holder.isCompleted && waiting.isCompleted && paused() }
        assertEquals("only the call holding the lock asked for a task", 1, launches)
        assertEquals("the call that waited took no slot", 0, claims)
        assertNull(running.latest.value)
        assertEquals(pausedText, answerOf(waiting).text())
        assertEquals(pausedText, answerOf(submitted(3)).text())
        assertPausedNotification()

        service.onStartCommand(notificationAction(R.string.toolserver_allow), 0, 3)
        idle()
        assertFalse(paused())
        val allowed = submitted(4)
        awaitUntil("a task opened for the call") { running.latest.value != null }
        assertEquals(1, claims)
        assertEquals(TaskOrigin.COMPUTER, controller.view.value.origin)
        assertTrue(allowed.isCompleted)
    }

    @Test
    fun aToolCallWaitingForTheLockAsThePauseIsAskedForWhileATaskRunGivesWayOpensNoTask() {
        val service = listening()
        anIdleTaskRun()
        val waitingRun =
            scope.async {
                withTimeout(
                    TIMEOUT_MS,
                ) { controller.run("second", TaskOptions(unattended = true)) }
            }
        idle()
        assertFalse(waitingRun.isCompleted)
        val held = Holding(beforeTheSlot = true).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)
        val waiting = submitted(2)

        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        idle()
        assertTrue(requireNotNull(served).paused)
        held.release.complete(Unit)
        idle()
        first.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        assertEquals(RunStart.Busy, runBlocking { withTimeout(TIMEOUT_MS) { waitingRun.await() } })

        awaitUntil(
            "both calls and the pause crossed the lock",
        ) { holder.isCompleted && waiting.isCompleted && paused() }
        assertEquals("the call that waited asked for no task", 1, launches)
        assertEquals("no tool task took the slot", 0, claims)
        assertNull(requireNotNull(served).tasks.openTask)
        assertEquals(1, openings)
        assertEquals(pausedText, answerOf(waiting).text())
        assertEquals(pausedText, answerOf(holder).text())
        assertPausedNotification()
    }

    @Test
    fun aToolCallWaitingForTheLockAsThePauseIsAskedForIsNotQueuedInTheTaskTheHolderOpened() {
        val service = listening()
        val held = Holding(beforeTheSlot = false).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)
        assertEquals("the holder took the slot", 1, claims)
        val waiting = submitted(2)

        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        idle()
        held.release.complete(Unit)
        awaitUntil(
            "both calls and the pause crossed the lock",
        ) { holder.isCompleted && waiting.isCompleted && paused() }
        val running = requireNotNull(served)
        val queued = runBlocking { waiting.await() }
        assertEquals("refused before it is queued in the task", "Refusal", queued.javaClass.simpleName)
        assertEquals(pausedText, answerOf(waiting).text())
        assertEquals("the call holding the lock opened its task", 1, launches)
        awaitUntil("the pause ended the holder's task") {
            running.tasks.openTask == null &&
                running.latest.value
                    ?.phase
                    ?.value is Phase.Stopped
        }
        assertEquals(pausedText, answerOf(submitted(3)).text())
        assertPausedNotification()
    }

    @Test
    fun aToolCallWaitingForTheLockIsRefusedOnceThePauseIsAskedForWithTheSlotAndTheTasksSeeingItAlike() {
        val service = listening()
        val held = Holding(beforeTheSlot = false).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)
        assertEquals("the holder took the slot", 1, claims)
        val waiting = submitted(2)
        assertFalse("waits for the holder's lock", waiting.isCompleted)

        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        val running = requireNotNull(served)
        assertEquals("counted as asked for", 1L, running.pauseRequests)
        assertTrue("the slot sees it", running.paused)
        assertTrue("the tasks see the same pause", running.tasks.pausePending)
        assertFalse("not through yet", running.tasks.paused.value)

        held.release.complete(Unit)
        awaitUntil(
            "both calls and the pause crossed the lock",
        ) { holder.isCompleted && waiting.isCompleted && paused() }
        assertEquals(
            "refused before it is queued in the task",
            "Refusal",
            runBlocking { waiting.await() }.javaClass.simpleName,
        )
        assertEquals(pausedText, answerOf(waiting).text())
        assertFalse(running.tasks.pausePending)
        assertEquals(1L, running.pauseRequests)
    }

    @Test
    fun aPauseAskedForOfTheTasksThemselvesIsThePauseTheSlotSees() {
        listening()
        val held = Holding(beforeTheSlot = false).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)
        val waiting = submitted(2)
        val running = requireNotNull(served)

        val pause = scope.async(start = CoroutineStart.UNDISPATCHED) { running.tasks.pause() }
        assertFalse("waits for the holder's lock", pause.isCompleted)
        assertTrue("one registration: the slot sees the tasks' pause", running.paused)
        assertEquals(1L, running.pauseRequests)

        held.release.complete(Unit)
        awaitUntil(
            "both calls and the pause crossed the lock",
        ) { holder.isCompleted && waiting.isCompleted && paused() }
        assertEquals(pausedText, answerOf(waiting).text())
        assertTrue(running.paused)
        assertEquals(1L, running.pauseRequests)
    }

    @Test
    fun cancellingOneOfTwoPausesAskedForLeavesTheOtherInForce() {
        listening()
        val held = Holding(beforeTheSlot = false).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)
        val waiting = submitted(2)
        val running = requireNotNull(served)

        val cancelled = scope.async(start = CoroutineStart.UNDISPATCHED) { running.pause() }
        scope.async(start = CoroutineStart.UNDISPATCHED) { running.pause() }
        cancelled.cancel()
        idle()
        assertTrue("the other pause still counts", running.paused)
        assertTrue(running.tasks.pausePending)
        assertEquals("both stay counted", 2L, running.pauseRequests)

        held.release.complete(Unit)
        awaitUntil(
            "both calls and the pause crossed the lock",
        ) { holder.isCompleted && waiting.isCompleted && paused() }
        assertEquals(
            "refused before it is queued in the task",
            "Refusal",
            runBlocking { waiting.await() }.javaClass.simpleName,
        )
        assertEquals(pausedText, answerOf(waiting).text())
        assertFalse(running.tasks.pausePending)
    }

    @Test
    fun theOneCallHoldingTheLockBeforeTakingTheSlotAsThePauseIsAskedForWhileAnIdleTaskRunGivesWayOpensNothing() =
        theOneCallHoldingTheLockBeforeTakingTheSlot(phonesOwn = false)

    @Test
    fun theOneCallHoldingTheLockBeforeTakingTheSlotAsThePauseIsAskedForWhileThePhonesIdleTaskGivesWayOpensNothing() =
        theOneCallHoldingTheLockBeforeTakingTheSlot(phonesOwn = true)

    /**
     * The one call holding the lock, not past taking the slot, as the pause is asked for while a
     * `task_run` waits for the task shown ([phonesOwn]: the phone's own, else a `task_run`'s) to give
     * way: neither opens a task, and the server ends paused, refusing what comes after.
     */
    private fun theOneCallHoldingTheLockBeforeTakingTheSlot(phonesOwn: Boolean) {
        val service = listening()
        if (phonesOwn) anIdleChatTask() else anIdleTaskRun()
        val waitingRun =
            scope.async {
                withTimeout(
                    TIMEOUT_MS,
                ) { controller.run("second", TaskOptions(unattended = true)) }
            }
        idle()
        val held = Holding(beforeTheSlot = true).also { holding = it }
        val holder = submitted(1)
        idle()
        assertTrue(held.entered.isCompleted)

        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        idle()
        first.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        assertEquals(RunStart.Busy, runBlocking { withTimeout(TIMEOUT_MS) { waitingRun.await() } })
        assertEquals(1, openings)

        held.release.complete(Unit)
        awaitUntil("the call and the pause crossed the lock") {
            holder.isCompleted && paused() &&
                !controller.view.value.busy
        }
        assertEquals("asked for the slot once a pause was asked for: refused", pausedText, answerOf(holder).text())
        assertEquals(0, claims)
        assertNull(requireNotNull(served).tasks.openTask)
        assertEquals(pausedText, answerOf(submitted(2)).text())
        assertEquals(
            RunStart.Busy,
            runBlocking {
                withTimeout(TIMEOUT_MS) { controller.run("third", TaskOptions(unattended = true)) }
            },
        )
        assertEquals(emptyList<String>(), next.run.followups)
        assertPausedNotification()
    }

    /** [first], a task the computer started, its turn over. */
    private fun anIdleTaskRun() {
        val start = runBlocking { withTimeout(TIMEOUT_MS) { controller.run("first", TaskOptions(unattended = true)) } }
        assertTrue(start is RunStart.Started)
        aTurnOver("first")
        assertEquals(TaskOrigin.RUN, controller.view.value.origin)
    }

    /** [first], the phone's own, its turn over. */
    private fun anIdleChatTask() {
        controller.send("open mail")
        idle()
        aTurnOver("open mail")
        assertEquals(TaskOrigin.CHAT, controller.view.value.origin)
    }

    private fun aTurnOver(text: String) {
        first.append(TurnStarted(1))
        first.append(command(text))
        first.append(TurnEnded(1, TurnEndReason.COMPLETED))
        first.run.phase.value = Phase.Done
        idle()
        assertFalse(controller.view.value.busy)
    }
}

private const val TIMEOUT_MS = 5_000L
