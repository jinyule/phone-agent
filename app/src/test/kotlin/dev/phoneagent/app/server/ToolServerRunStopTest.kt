package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.server.ToolServerService.Shown
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * The server's notification while a task the computer started works: it offers Stop for that
 * task, not Pause. Stop (also a Pause posted before the task worked) stops the task and pauses the
 * computer, which is told paused only once the task has stopped; Allow again lets the computer
 * start tasks anew. A Stop for another task does nothing.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerRunStopTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val task = FakeTask(id = TaskId("test-run"))
    private val slot = TaskController(scope) { _, _ -> task.started }
    private val hub =
        ToolServerHub(context, store, slot, Dispatchers.Main.immediate, Dispatchers.Main.immediate, FakeParts())
    private var service: ServiceController<ToolServerService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun end() {
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        service?.destroy()
        idle()
        scope.cancel()
    }

    private fun text(): String? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .getNotification(NotificationIds.TOOL_SERVER)
            ?.extras
            ?.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()

    private fun actions(): List<String> =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .getNotification(NotificationIds.TOOL_SERVER)
            ?.actions
            .orEmpty()
            .map { it.title.toString() }

    private fun paused(): Boolean = (hub.state.value as? ServerState.Listening)?.paused == true

    /** The service, its server listening, and a task the computer started that works. */
    private fun working(): ToolServerService {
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
        val start =
            runBlocking { withTimeout(TIMEOUT_MS) { slot.run("open settings", TaskOptions(unattended = true)) } }
        assertTrue(start is RunStart.Started)
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("open settings"))
        idle()
        assertTrue(slot.view.value.busy)
        return started.get()
    }

    private fun ToolServerService.started(
        action: String,
        data: Uri? = null,
    ) {
        onStartCommand(Intent(context, ToolServerService::class.java).setAction(action).setData(data), 0, 2)
        idle()
    }

    private fun stopOf(task: TaskId): Uri = Uri.fromParts("phoneagent-task", task.value, null)

    /** The task's run stopped as the runtime records it: its turn ends, then its phase. */
    private fun stopped() {
        task.append(TurnEnded(1, TurnEndReason.STOPPED))
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
    }

    @Test
    fun whileTheTaskWorksTheNotificationOffersStopForIt() {
        working()
        assertEquals(context.getString(R.string.toolserver_working, FAKE_PORT), text())
        assertEquals(
            listOf(context.getString(R.string.toolserver_stop_task), context.getString(R.string.toolserver_turn_off)),
            actions(),
        )
    }

    @Test
    fun itsStopStopsTheTaskAndPausesTheComputerWhichIsToldPausedOnceTheTaskStopped() {
        val service = working()

        service.started(ToolServerService.ACTION_STOP_TASK, stopOf(task.id))
        assertEquals(listOf(StopCause.USER), task.run.stops)
        assertTrue("the computer is paused", paused())
        assertEquals("the task stops", context.getString(R.string.toolserver_task_stopping), text())
        assertEquals(listOf(context.getString(R.string.toolserver_turn_off)), actions())

        stopped()
        assertEquals(context.getString(R.string.toolserver_paused, FAKE_PORT), text())
        assertEquals(
            listOf(context.getString(R.string.toolserver_allow), context.getString(R.string.toolserver_turn_off)),
            actions(),
        )

        service.started(ToolServerService.ACTION_ALLOW)
        assertTrue("allowed again", !paused())
    }

    @Test
    fun aStopForAnotherTaskDoesNothing() {
        val service = working()

        service.started(ToolServerService.ACTION_STOP_TASK, stopOf(TaskId("test-another")))
        service.started(ToolServerService.ACTION_STOP_TASK, Uri.parse("phoneagent-task:"))
        service.started(ToolServerService.ACTION_STOP_TASK)
        assertEquals(emptyList<StopCause>(), task.run.stops)
        assertTrue(!paused())
    }

    @Test
    fun aPausePostedBeforeTheTaskWorkedStopsItToo() {
        val service = working()

        service.started(ToolServerService.ACTION_PAUSE)
        assertEquals(listOf(StopCause.USER), task.run.stops)
        assertTrue(paused())
        assertEquals(context.getString(R.string.toolserver_task_stopping), text())
    }

    @Test
    fun theChatsStopOfTheTaskPausesTheComputerToo() {
        working()

        slot.stop()
        idle()
        assertEquals(listOf(StopCause.USER), task.run.stops)
        assertTrue(paused())
        assertEquals(context.getString(R.string.toolserver_task_stopping), text())
    }

    @Test
    fun theComputersOwnCancelPausesNothing() {
        working()
        val tracked = checkNotNull(slot.find(task.id))
        val cancel = scope.launch { tracked.cancel() }
        idle()
        stopped()
        assertTrue(cancel.isCompleted)
        assertEquals(listOf(StopCause.USER), task.run.stops)
        assertTrue(!paused())
    }

    @Test
    fun whatItSaysOfATaskTheComputerStarted() {
        val listening = ServerState.Listening(PORT, paused = false)
        val paused = ServerState.Listening(PORT, paused = true)
        val run = TaskId("test-run")
        val working = TaskView(origin = TaskOrigin.RUN, handed = 1, task = run)
        val opening = TaskView(origin = TaskOrigin.RUN, starting = true)
        assertEquals(Shown(R.string.toolserver_working, PORT, stop = run), Shown.of(listening, working))
        assertEquals(
            "no Stop until its id is known",
            Shown(R.string.toolserver_working, PORT),
            Shown.of(listening, opening),
        )
        assertEquals(Shown(R.string.toolserver_task_stopping), Shown.of(paused, working))
        assertEquals(
            Shown(R.string.toolserver_paused, PORT, allow = true),
            Shown.of(paused, TaskView(origin = TaskOrigin.RUN)),
        )
        assertEquals(
            "a tool task is still paused, not stopped",
            Shown(R.string.toolserver_paused, PORT, allow = true),
            Shown.of(paused, TaskView(origin = TaskOrigin.COMPUTER, working = true)),
        )
    }

    @Test
    fun aStopNamesItsTaskInTheIntentsData() {
        val named = Intent().setData(Uri.fromParts("phoneagent-task", "test-run", null))
        assertEquals(TaskId("test-run"), stoppedTaskOf(named))
        assertNull(stoppedTaskOf(Intent().setData(Uri.fromParts("phoneagent-prompt", "test-run", null))))
        assertNull(stoppedTaskOf(Intent()))
    }
}

private const val TIMEOUT_MS = 2_000L
private const val PORT = 29_471
