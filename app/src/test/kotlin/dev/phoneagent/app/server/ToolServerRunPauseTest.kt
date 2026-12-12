package dev.phoneagent.app.server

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
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * The user pausing the computer from the server's notification while a `task_run` waits for the
 * task shown to give way, as another of the computer's calls holds its tasks' lock, so the pause
 * itself has to wait: the pause counts as soon as it is asked for, so the `task_run` opens no task
 * and hands no command, also once the computer is allowed again; one asked for after that opens as
 * usual. A pause cancelled while it waits is no longer told as one.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerRunPauseTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val task = FakeTask(id = TaskId("test-first"))
    private val next = FakeTask(id = TaskId("test-next"))
    private var openings = 0
    private val slot = TaskController(scope) { _, _ -> if (openings++ == 0) task.started else next.started }
    private val launcherEntered = CompletableDeferred<Unit>()
    private val releaseLauncher = CompletableDeferred<Unit>()
    private var served: ServerTasks? = null
    private val seen =
        object : SharedTaskSlot by slot {
            override fun serve(
                tasks: ExternalTasks?,
                computer: Any?,
            ): Job? {
                served = tasks as? ServerTasks
                return slot.serve(tasks, computer)
            }
        }

    /** A tool call's launcher that holds the computer's tasks' lock until [releaseLauncher]. */
    private val parts =
        FakeParts { app ->
            object : ClientLauncher by app {
                override suspend fun launch(model: ChatModel): ClientLaunch? {
                    launcherEntered.complete(Unit)
                    releaseLauncher.await()
                    return null
                }
            }
        }
    private val hub = ToolServerHub(context, store, seen, Dispatchers.Main.immediate, Dispatchers.Main.immediate, parts)
    private var service: ServiceController<ToolServerService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun end() {
        releaseLauncher.complete(Unit)
        task.run.phase.value = Phase.Stopped(StopCause.USER)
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
        Tasks.install(context, slot)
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

    /** [task], a task the computer started, its turn over. */
    private fun anIdleTaskRun() {
        val start =
            runBlocking { withTimeout(TIMEOUT_MS) { slot.run("open settings", TaskOptions(unattended = true)) } }
        assertTrue(start is RunStart.Started)
        task.append(TurnStarted(1))
        task.append(command("open settings"))
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()
        assertEquals(TaskOrigin.RUN, slot.view.value.origin)
        assertFalse(slot.view.value.busy)
    }

    /** [task], the phone's own, its turn over. */
    private fun anIdleChatTask() {
        slot.send("open mail")
        idle()
        task.append(TurnStarted(1))
        task.append(command("open mail"))
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()
        assertEquals(TaskOrigin.CHAT, slot.view.value.origin)
        assertFalse(slot.view.value.busy)
    }

    /** A `task_run` waiting for [task] to give way. */
    private fun aTaskRunWaiting(): Deferred<RunStart> {
        val waiting =
            scope.async {
                withTimeout(
                    TIMEOUT_MS,
                ) { slot.run("asked for before the pause", TaskOptions(unattended = true)) }
            }
        idle()
        assertFalse(waiting.isCompleted)
        assertEquals("the task shown gives way", listOf(StopCause.USER), task.run.stops)
        return waiting
    }

    /** Another of the computer's calls, holding its tasks' lock in its launcher. */
    private fun aToolCallHoldingTheLock(): Deferred<*> {
        val tasks = requireNotNull(served).tasks
        val call = scope.async { withTimeout(TIMEOUT_MS) { tasks.submit(observeCall()) } }
        idle()
        assertTrue(launcherEntered.isCompleted)
        return call
    }

    private fun notificationAction(title: Int): Intent {
        val notification =
            shadowOf(
                context.getSystemService(NotificationManager::class.java),
            ).getNotification(NotificationIds.TOOL_SERVER)
        val button = notification.actions.single { it.title.toString() == context.getString(title) }
        return shadowOf(button.actionIntent).savedIntent
    }

    /** The notification's Pause, delivered while the pause has to wait for the tool call's lock. */
    private fun pausedWhileTheLockIsHeld(service: ToolServerService): Deferred<*> {
        val toolCall = aToolCallHoldingTheLock()
        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        idle()
        assertFalse("the pause waits for the lock", paused())
        return toolCall
    }

    /** The task shown stopped, the tool call let go of the lock: the `task_run`'s answer. */
    private fun answered(
        waiting: Deferred<RunStart>,
        toolCall: Deferred<*>,
    ): RunStart {
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        releaseLauncher.complete(Unit)
        idle()
        runBlocking { withTimeout(TIMEOUT_MS) { toolCall.await() } }
        assertTrue("the pause went through", paused())
        return runBlocking { withTimeout(TIMEOUT_MS) { waiting.await() } }
    }

    @Test
    fun aPauseWaitingForTheLockKeepsATaskRunWaitingForAnIdleTaskRunFromOpening() {
        val service = listening()
        anIdleTaskRun()
        val waiting = aTaskRunWaiting()
        val toolCall = pausedWhileTheLockIsHeld(service)

        assertEquals(RunStart.Busy, answered(waiting, toolCall))
        assertEquals("no task opened in its place", 1, openings)
        assertEquals(emptyList<String>(), next.run.followups)
    }

    @Test
    fun aPauseWaitingForTheLockKeepsATaskRunWaitingForThePhonesIdleTaskFromOpening() {
        val service = listening()
        anIdleChatTask()
        val waiting = aTaskRunWaiting()
        val toolCall = pausedWhileTheLockIsHeld(service)

        assertEquals(RunStart.Busy, answered(waiting, toolCall))
        assertEquals("no task opened in its place", 1, openings)
        assertEquals(emptyList<String>(), next.run.followups)
    }

    @Test
    fun aTaskRunAskedForBeforeAPauseOpensNoTaskOnceTheComputerIsAllowedAgainButOneAskedForAfterDoes() {
        val service = listening()
        anIdleTaskRun()
        val waiting = aTaskRunWaiting()
        service.onStartCommand(notificationAction(R.string.toolserver_pause), 0, 2)
        idle()
        assertTrue(paused())
        service.onStartCommand(notificationAction(R.string.toolserver_allow), 0, 3)
        idle()
        assertFalse(paused())

        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        assertEquals(RunStart.Busy, runBlocking { withTimeout(TIMEOUT_MS) { waiting.await() } })
        assertEquals(emptyList<String>(), next.run.followups)

        val fresh =
            runBlocking { withTimeout(TIMEOUT_MS) { slot.run("asked for after", TaskOptions(unattended = true)) } }
        assertTrue(fresh is RunStart.Started)
        assertEquals(listOf("asked for after"), next.run.followups)
    }

    @Test
    fun aPauseCancelledWhileItWaitsForTheLockIsNoLongerToldAsOneButStaysCounted() {
        listening()
        val tasks = requireNotNull(served)
        val toolCall = aToolCallHoldingTheLock()
        val pause = scope.launch { tasks.pause() }
        idle()
        assertTrue("told paused as soon as asked for", tasks.paused)
        assertEquals(1L, tasks.pauseRequests)

        pause.cancel()
        idle()
        assertFalse("a pause taken back is not told", tasks.paused)
        assertEquals("still counted", 1L, tasks.pauseRequests)
        releaseLauncher.complete(Unit)
        idle()
        runBlocking { withTimeout(TIMEOUT_MS) { toolCall.await() } }
        assertFalse(paused())
        assertFalse(tasks.paused)
    }
}

private const val TIMEOUT_MS = 2_000L
