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
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
 * The server's notification while a task the computer started works: it offers Stop for that
 * task, not Pause. Stop (also a Pause posted before the task worked) stops the task and pauses the
 * computer, which is told paused only once the task has stopped; Allow again lets the computer
 * start tasks anew. A Stop for another task does nothing, nor does one for the same task once it is
 * the phone's own (the server closed meanwhile). A `task_run` waiting for the task shown
 * to give way opens no task once the user stopped that task or paused the computer meanwhile.
 * A model retry of the phone's own task leaves the server's notification as it was.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerRunStopTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val task = FakeTask(id = TaskId("test-run"))
    private val next = FakeTask(id = TaskId("test-next-run"))
    private var openings = 0
    private val slot = TaskController(scope) { _, _ -> if (openings++ == 0) task.started else next.started }
    private val hub =
        ToolServerHub(context, store, slot, Dispatchers.Main.immediate, Dispatchers.Main.immediate, FakeParts())
    private var service: ServiceController<ToolServerService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun end() {
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        next.run.phase.value = Phase.Stopped(StopCause.USER)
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

    /** The service, its server listening. */
    private fun listening() {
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
    }

    /** The service, its server listening, and a task the computer started that works. */
    private fun working(): ToolServerService {
        listening()
        val start =
            runBlocking { withTimeout(TIMEOUT_MS) { slot.run("open settings", TaskOptions(unattended = true)) } }
        assertTrue(start is RunStart.Started)
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("open settings"))
        idle()
        assertTrue(slot.view.value.busy)
        return checkNotNull(service).get()
    }

    @Test
    fun aModelTaskTheComputerStartedShowsItsRetryAndFailure() {
        working()
        task.append(RequestRetry(2, 0, ModelErrorKind.NETWORK))
        idle()
        assertEquals(context.getString(R.string.chat_model_retrying), text())
        assertTrue(context.getString(R.string.toolserver_stop_task) in actions())

        task.append(AssistantAttempt(2, ModelErrorKind.NETWORK, "error"))
        task.append(TurnEnded(1, TurnEndReason.FAILED))
        task.run.phase.value = Phase.Idle
        idle()
        val failure =
            shadowOf(context.getSystemService(NotificationManager::class.java))
                .getNotification(NotificationIds.MODEL_FAILURE)
        assertEquals(context.getString(R.string.kind_network), failure?.extras?.getString(Notification.EXTRA_TEXT))
        assertTrue(context.getString(R.string.toolserver_pause) in actions())
    }

    @Test
    fun aRetryOfThePhonesOwnTaskLeavesTheServersNotificationAlone() {
        listening()
        val shown = context.getString(R.string.toolserver_listening, FAKE_PORT)
        assertEquals(shown, text())
        slot.send("phone command")
        idle()
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("phone command"))
        task.append(RequestRetry(2, 0, ModelErrorKind.NETWORK))
        idle()
        assertEquals(TaskOrigin.CHAT, slot.view.value.origin)
        assertTrue(slot.view.value.retryingModel)
        assertEquals("the phone's notification shows the retry, not the server's", shown, text())
    }

    private fun ToolServerService.started(
        action: String,
        data: Uri? = null,
    ) {
        onStartCommand(Intent(context, ToolServerService::class.java).setAction(action).setData(data), 0, 2)
        idle()
    }

    private fun stopOf(task: TaskId): Uri = Uri.fromParts("phoneagent-task", task.value, null)

    /** The Stop the notification offers now, as it would be sent. */
    private fun offeredStop(): Intent {
        val notification =
            shadowOf(context.getSystemService(NotificationManager::class.java))
                .getNotification(NotificationIds.TOOL_SERVER)
        val title = context.getString(R.string.toolserver_stop_task)
        val stop = notification.actions.single { it.title.toString() == title }
        return shadowOf(stop.actionIntent).savedIntent
    }

    /** The task's turn is over: it has no work left. */
    private fun turnOver() {
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()
        assertFalse(slot.view.value.busy)
    }

    /** A next `task_run`, waiting for the task shown to give way. */
    private fun waitingForTheTaskShown(): Deferred<RunStart> {
        val call = scope.async { withTimeout(TIMEOUT_MS) { slot.run("open mail", TaskOptions(unattended = true)) } }
        idle()
        assertEquals(TaskOrigin.RUN, slot.view.value.origin)
        assertEquals(task.id, slot.view.value.task)
        assertEquals("the task shown is stopped to give way", listOf(StopCause.USER), task.run.stops)
        assertFalse(call.isCompleted)
        return call
    }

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
    fun aStopForTheTaskOnceItIsThePhonesOwnLeavesItAlone() {
        val service = working()
        val stop = offeredStop()
        val first = task.run

        // Another computer paired, the server restarts: the task becomes the phone's own, its run
        // stopped; the user goes on with it.
        store.pair(digestOf(OTHER))
        awaitUntil("its run told to stop") { first.stops.isNotEmpty() }
        task.append(TurnEnded(1, TurnEndReason.STOPPED))
        first.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("listening again") { hub.state.value == ServerState.Listening(FAKE_PORT, paused = false) }
        assertEquals(TaskOrigin.CHAT, slot.view.value.origin)
        assertEquals(task.id, slot.view.value.task)
        slot.send("go on")
        awaitUntil("its next run") { task.runs.size == 2 }
        val continued = task.run
        assertEquals(listOf("go on"), continued.followups)
        continued.phase.value = Phase.Running(2, 1)
        idle()

        service.onStartCommand(stop, 0, 2)
        idle()
        assertEquals("the user's own run is left alone", emptyList<StopCause>(), continued.stops)
        assertFalse("the computer is not paused", paused())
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
    fun aStopFromTheNotificationWhileATaskRunWaitsForTheTaskToGiveWayOpensNoTask() {
        val service = working()
        val stop = offeredStop()
        turnOver()
        val call = waitingForTheTaskShown()

        service.onStartCommand(stop, 0, 2)
        idle()
        assertTrue(paused())
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()

        assertEquals(RunStart.Busy, runBlocking { call.await() })
        assertEquals("no task opened in its place", 1, openings)
        assertEquals(emptyList<String>(), next.run.followups)
        assertEquals(context.getString(R.string.toolserver_paused, FAKE_PORT), text())
    }

    @Test
    fun aPauseFromTheNotificationWhileATaskRunWaitsForTheTaskToGiveWayOpensNoTask() {
        val service = working()
        turnOver()
        assertEquals(
            listOf(context.getString(R.string.toolserver_pause), context.getString(R.string.toolserver_turn_off)),
            actions(),
        )
        val call = waitingForTheTaskShown()

        service.started(ToolServerService.ACTION_PAUSE)
        assertTrue(paused())
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()

        assertEquals(RunStart.Busy, runBlocking { call.await() })
        assertEquals("no task opened in its place", 1, openings)
        assertEquals(emptyList<String>(), next.run.followups)
        assertEquals(context.getString(R.string.toolserver_paused, FAKE_PORT), text())
        assertEquals(
            listOf(context.getString(R.string.toolserver_allow), context.getString(R.string.toolserver_turn_off)),
            actions(),
        )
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
        val opening = TaskView(origin = TaskOrigin.RUN, starting = true, started = 1)
        assertEquals(
            "its Stop names it by its id once known",
            Shown(R.string.toolserver_working, PORT, stop = run),
            Shown.of(listening, working.copy(started = 1)),
        )
        assertEquals(
            "by its number while it opens",
            Shown(R.string.toolserver_working, PORT, stopStarted = 1),
            Shown.of(listening, opening),
        )
        assertEquals(Shown(R.string.toolserver_task_stopping), Shown.of(paused, working))
        assertEquals(Shown(R.string.toolserver_task_stopping), Shown.of(paused, opening))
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

    @Test
    fun aStopNamesTheTaskWhileItOpensByItsNumberInTheIntentsData() {
        val numbered = Intent().setData(Uri.fromParts("phoneagent-started", "1", null))
        assertEquals(1, stoppedStartOf(numbered))
        assertNull(stoppedStartOf(Intent().setData(Uri.fromParts("phoneagent-task", "1", null))))
        assertNull(stoppedStartOf(Intent().setData(Uri.fromParts("phoneagent-started", "test-run", null))))
        assertNull(stoppedStartOf(Intent()))
    }
}

private const val TIMEOUT_MS = 2_000L
private const val PORT = 29_471
