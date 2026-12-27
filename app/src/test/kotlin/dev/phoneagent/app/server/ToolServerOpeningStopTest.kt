package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * The server's notification while a task the computer started (`task_run`) opens, before its id is
 * known: it offers Stop for that task. The Stop stops the task as the chat's Stop does then (once
 * it is open, before it is given its command) and pauses the computer, which gets the task it
 * asked for, stopped. Posted while the task opened and sent once it is open, the Stop still names
 * that task and stops it; arriving with the opening, it stops the task once either way. It does
 * nothing to a task the computer started after, nor to the task once it is the phone's own; nor
 * does a Stop that names no task stop the phone's own task.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerOpeningStopTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val task = FakeTask(id = TaskId("test-run"))
    private val next = FakeTask(id = TaskId("test-next-run"))
    private var openings = 0

    /** Holds the start of the next task opened until completed. */
    private var startGate: CompletableDeferred<Unit>? = null
    private val slot =
        TaskController(scope) { _, _ ->
            startGate?.await()
            if (openings++ == 0) task.started else next.started
        }
    private val hub =
        ToolServerHub(context, store, slot, Dispatchers.Main.immediate, Dispatchers.Main.immediate, FakeParts())
    private var service: ServiceController<ToolServerService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun end() {
        startGate?.complete(Unit)
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        next.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        service?.destroy()
        idle()
        scope.cancel()
    }

    private fun notification(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(NotificationIds.TOOL_SERVER)

    private fun text(): String? = notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun actions(): List<String> = notification()?.actions.orEmpty().map { it.title.toString() }

    private fun paused(): Boolean = (hub.state.value as? ServerState.Listening)?.paused == true

    private val stopTitle get() = context.getString(R.string.toolserver_stop_task)

    private val turnOffTitle get() = context.getString(R.string.toolserver_turn_off)

    /** The Stop the notification offers now, as it would be sent. */
    private fun offeredStop(): Intent {
        val stop = checkNotNull(notification()).actions.single { it.title.toString() == stopTitle }
        return shadowOf(stop.actionIntent).savedIntent
    }

    /** The service, its server listening. */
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

    /** A `task_run` with [command] whose task opens: its start waits for [startGate]. */
    private fun opening(command: String): Deferred<RunStart> {
        startGate = CompletableDeferred()
        val call = scope.async { withTimeout(TIMEOUT_MS) { slot.run(command, TaskOptions(unattended = true)) } }
        idle()
        val view = slot.view.value
        assertEquals(TaskOrigin.RUN, view.origin)
        assertTrue("it opens", view.starting)
        assertNull("its id is not known yet", view.task)
        assertFalse(call.isCompleted)
        return call
    }

    /** Lets the task being opened open. */
    private fun open() {
        checkNotNull(startGate).complete(Unit)
        idle()
    }

    private fun ToolServerService.sent(stop: Intent) {
        onStartCommand(stop, 0, 2)
        idle()
    }

    /** The task the computer gets for its `task_run` [call], which has returned. */
    private fun given(call: Deferred<RunStart>): TaskId {
        assertTrue("returned", call.isCompleted)
        val start = runBlocking { call.await() }
        return (start as RunStart.Started).task.id
    }

    @Test
    fun whileTheTaskOpensTheNotificationOffersStopForIt() {
        listening()
        opening("open settings")

        assertEquals(context.getString(R.string.toolserver_working, FAKE_PORT), text())
        assertEquals(listOf(stopTitle, turnOffTitle), actions())
    }

    @Test
    fun itsStopPausesTheComputerAtOnceAndStopsTheTaskOnceOpenWithoutItsCommand() {
        val service = listening()
        val call = opening("open settings")
        assertEquals(listOf(stopTitle, turnOffTitle), actions())

        service.sent(offeredStop())
        assertTrue("the computer is paused", paused())
        assertEquals(context.getString(R.string.toolserver_task_stopping), text())
        assertEquals("nothing open to stop yet", emptyList<StopCause>(), task.run.stops)

        open()
        assertEquals("stopped as soon as it is open", listOf(StopCause.USER), task.run.stops)
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()

        assertEquals("the computer gets the task it asked for", task.id, given(call))
        assertNotNull("and follows it", slot.find(task.id))
        assertEquals("given no command", emptyList<String>(), task.run.followups)
        assertEquals("no task opened in its place", 1, openings)
        assertEquals(context.getString(R.string.toolserver_paused, FAKE_PORT), text())
    }

    @Test
    fun aStopPostedWhileTheTaskOpenedStopsItOnceItIsOpen() {
        val service = listening()
        val call = opening("open settings")
        assertEquals(listOf(stopTitle, turnOffTitle), actions())
        val stop = offeredStop()

        open()
        assertEquals(task.id, given(call))
        assertEquals(task.id, slot.view.value.task)
        assertEquals(listOf("open settings"), task.run.followups)

        service.sent(stop)
        assertEquals(listOf(StopCause.USER), task.run.stops)
        assertTrue("the computer is paused", paused())
        assertEquals(context.getString(R.string.toolserver_task_stopping), text())
    }

    /**
     * The task opens and the Stop posted while it opened arrives on the main thread one right
     * after the other, [stopFirst] or not: the task is stopped once, the computer gets it and is
     * paused, and no other task opens.
     */
    private fun stopAndOpenTogether(stopFirst: Boolean) {
        val service = listening()
        val call = opening("open settings")
        assertEquals(listOf(stopTitle, turnOffTitle), actions())
        val stop = offeredStop()
        val gate = checkNotNull(startGate)

        val main = Handler(Looper.getMainLooper())
        val opened = Runnable { gate.complete(Unit) }
        val stopped = Runnable { service.onStartCommand(stop, 0, 2) }
        if (stopFirst) {
            main.post(stopped)
            main.post(opened)
        } else {
            main.post(opened)
            main.post(stopped)
        }
        idle()
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()

        assertEquals("stopped once", listOf(StopCause.USER), task.run.stops)
        assertEquals(task.id, given(call))
        assertEquals("no task opened in its place", 1, openings)
        assertTrue("the computer is paused", paused())
        assertEquals(context.getString(R.string.toolserver_paused, FAKE_PORT), text())
    }

    @Test
    fun aStopArrivingJustBeforeTheTaskIsOpenStopsItOnceAndGivesItNoCommand() {
        stopAndOpenTogether(stopFirst = true)
        assertEquals(emptyList<String>(), task.run.followups)
    }

    @Test
    fun aStopArrivingJustAfterTheTaskIsOpenStopsItOnceAfterItTookItsCommand() {
        stopAndOpenTogether(stopFirst = false)
        assertEquals(listOf("open settings"), task.run.followups)
    }

    @Test
    fun aStopPostedWhileAnEarlierTaskOpenedLeavesTheNextOneAlone() {
        val service = listening()
        val call = opening("open settings")
        assertEquals(listOf(stopTitle, turnOffTitle), actions())
        val stale = offeredStop()
        open()
        assertEquals(task.id, given(call))
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("open settings"))
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()
        assertFalse(slot.view.value.busy)

        startGate = CompletableDeferred()
        val nextCall = scope.async { withTimeout(TIMEOUT_MS) { slot.run("open mail", TaskOptions(unattended = true)) } }
        idle()
        // The task shown gives way: its run is stopped and waited for.
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        assertTrue("the next task opens", slot.view.value.starting)
        assertNull(slot.view.value.task)
        assertEquals(listOf(stopTitle, turnOffTitle), actions())
        assertNotEquals("its own Stop names it", stale.data, offeredStop().data)

        service.sent(stale)
        assertFalse("the computer is not paused", paused())
        open()
        assertEquals(next.id, given(nextCall))
        assertEquals(emptyList<StopCause>(), next.run.stops)
        assertEquals(listOf("open mail"), next.run.followups)
    }

    @Test
    fun aStopPostedWhileTheTaskOpenedLeavesItAloneOnceItIsThePhonesOwn() {
        val service = listening()
        val call = opening("open settings")
        assertEquals(listOf(stopTitle, turnOffTitle), actions())
        val stale = offeredStop()
        open()
        assertEquals(task.id, given(call))
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("open settings"))
        idle()
        val first = task.run

        // Another computer paired, the server restarts: the task becomes the phone's own, its run
        // stopped, and keeps its number; the user goes on with it.
        store.pair(digestOf(OTHER))
        awaitUntil("its run told to stop") { first.stops.isNotEmpty() }
        task.append(TurnEnded(1, TurnEndReason.STOPPED))
        first.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("listening again") { hub.state.value == ServerState.Listening(FAKE_PORT, paused = false) }
        slot.send("go on")
        awaitUntil("its next run") { task.runs.size == 2 }
        val continued = task.run
        continued.phase.value = Phase.Running(2, 1)
        idle()
        val view = slot.view.value
        assertEquals(TaskOrigin.CHAT, view.origin)
        assertEquals(task.id, view.task)
        assertEquals("the number the Stop names", stoppedStartOf(stale), view.started)
        assertTrue(view.busy)

        service.sent(stale)
        assertEquals("the user's own run is left alone", emptyList<StopCause>(), continued.stops)
        assertFalse("the computer is not paused", paused())
    }

    @Test
    fun aStopNamingNoTaskLeavesThePhonesOwnTaskAlone() {
        val service = listening()
        slot.send("phone command")
        idle()
        task.run.phase.value = Phase.Running(1, 1)
        task.append(TurnStarted(1))
        task.append(command("phone command"))
        idle()
        val view = slot.view.value
        assertEquals(TaskOrigin.CHAT, view.origin)
        assertNull("it has no number", view.started)
        assertTrue(view.busy)

        service.sent(Intent(context, ToolServerService::class.java).setAction(ToolServerService.ACTION_STOP_TASK))
        assertEquals("the user's own run is left alone", emptyList<StopCause>(), task.run.stops)
        assertFalse("the computer is not paused", paused())
    }
}

private const val TIMEOUT_MS = 2_000L
