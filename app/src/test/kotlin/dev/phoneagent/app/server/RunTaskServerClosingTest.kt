package dev.phoneagent.app.server

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/**
 * A task the computer started ends with the server it came through: restarted, unpaired or gone
 * with its service, the server stops it while it works, and the next server cannot find it.
 */
@RunWith(AndroidJUnit4::class)
class RunTaskServerClosingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val computer = FakeTask(id = RUN)
    private val tasks = TaskController(scope) { _, _ -> computer.started }
    private val hub = ToolServerHub(context, store, tasks)
    private val serving = Serving(hub)
    private val port = freePort()

    @Before
    fun paired() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
    }

    @After
    fun stop() {
        serving.close()
        scope.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Runs the main looper for [SETTLE_MS], long enough for a server that does not wait to have closed. */
    private fun settle() {
        val until = System.nanoTime() + SETTLE_MS * 1_000_000
        while (System.nanoTime() < until) {
            idle()
            Thread.sleep(POLL_MS)
        }
    }

    private fun listening() = hub.state.value == ServerState.Listening(port, paused = false)

    /** A task the computer started with "open settings", its command handed and not yet taken. */
    private fun ranForTheComputer() {
        val start = runBlocking { tasks.run("open settings", TaskOptions(unattended = true)) }
        assertTrue("started: $start", start is RunStart.Started)
        idle()
        assertTrue(tasks.view.value.busy)
    }

    private fun stopsAsked(): List<StopCause> {
        awaitUntil("a stop asked") { computer.run.stops.isNotEmpty() }
        return computer.run.stops
    }

    @Test
    fun startedAnewTheServerStopsTheTaskThatWorksAndListensOnceItsStopIsRecorded() {
        serving.start()
        awaitUntil("listening") { listening() }
        ranForTheComputer()
        store.pair(digestOf(OTHER))
        assertEquals(listOf(StopCause.SERVER_CLOSED), stopsAsked())
        settle()
        assertEquals("waiting for the stop's record", ServerState.Starting, hub.state.value)

        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("listening again") { listening() }
        assertNull("the new server cannot find it", tasks.find(RUN))
        assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
    }

    @Test
    fun unpairedTheServerLeavesATaskWithoutWorkAloneButNoComputerFindsIt() {
        serving.start()
        awaitUntil("listening") { listening() }
        ranForTheComputer()
        computer.append(TurnStarted(1))
        computer.append(command("open settings"))
        computer.append(TurnEnded(1, TurnEndReason.COMPLETED))
        computer.run.phase.value = Phase.Done
        idle()

        store.unpair()
        awaitUntil("unpaired") { hub.state.value == ServerState.Unpaired && tasks.view.value.origin == TaskOrigin.CHAT }
        assertEquals(emptyList<StopCause>(), computer.run.stops)
        assertNull(tasks.find(RUN))
    }

    @Test
    fun unpairedTheServerStopsTheTaskThatWorks() {
        serving.start()
        awaitUntil("listening") { listening() }
        ranForTheComputer()
        store.unpair()
        assertEquals(listOf(StopCause.SERVER_CLOSED), stopsAsked())
        assertNull(tasks.find(RUN))
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("unpaired") { hub.state.value == ServerState.Unpaired }
    }

    @Test
    fun goneWithItsServiceTheServerStopsTheTaskThatWorksBeforeItIsDone() {
        ToolServerHub.install(context, hub)
        Tasks.install(context, tasks)
        val service =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
        awaitUntil("listening") { listening() }
        ranForTheComputer()

        service.destroy()
        assertEquals(listOf(StopCause.SERVER_CLOSED), stopsAsked())
        settle()
        assertTrue("closing waits for the stop's record", hub.serving)
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("closed") { !hub.serving }
        assertNull(tasks.find(RUN))
    }
}

private val RUN = TaskId("run-1")

private const val SETTLE_MS = 300L
private const val POLL_MS = 10L
