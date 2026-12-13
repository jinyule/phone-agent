package dev.phoneagent.app.server

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A server started anew for the same computer, its port or its screenshots changed, keeps the task
 * that computer started at work: the computer finds it by its id on the next server, there to
 * follow and to cancel. Whatever takes the computer away stops it as before.
 */
@RunWith(AndroidJUnit4::class)
class RunTaskServerRestartTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val computer = FakeTask(id = RUN)
    private val tasks = TaskController(scope) { _, _ -> computer.started }
    private val hub = ToolServerHub(context, store, tasks)
    private val serving = Serving(hub)
    private val port = freePort()
    private val calls = Executors.newSingleThreadExecutor()

    @Before
    fun listening() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
        serving.start()
        awaitUntil("listening") { listeningOn(port) }
        val start = runBlocking { tasks.run("open settings", TaskOptions(unattended = true)) }
        assertTrue("started: $start", start is RunStart.Started)
        idle()
        assertTrue("at work", tasks.view.value.busy)
    }

    @After
    fun stop() {
        // Stopped, so the last closing has no stop to wait for.
        computer.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        serving.close()
        scope.cancel()
        calls.shutdownNow()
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

    /** What [call] returns, made on another thread while this one runs the main looper. */
    private fun <T> answered(call: () -> T): T {
        val answer = calls.submit<T> { call() }
        awaitUntil("answered") { answer.isDone }
        return answer.get()
    }

    private fun listeningOn(port: Int) = hub.state.value == ServerState.Listening(port, paused = false)

    /** Starts the server anew with [settings] and waits until it listens on [on], the task kept at work. */
    private fun restartedWith(
        settings: ToolServerSettings,
        on: Int,
    ) {
        store.save(settings)
        settle()
        assertEquals("not stopped", emptyList<StopCause>(), computer.run.stops)
        awaitUntil("listening again") { listeningOn(on) }
        assertEquals("still the computer's", TaskOrigin.RUN, tasks.view.value.origin)
    }

    /** The report `task_status` of [RUN] gets on [port] with [bearer]; fails on an error result. */
    private fun status(
        port: Int,
        bearer: String = TOKEN,
    ): TaskReport {
        val result = toolCall(port, bearer, TaskTools.STATUS, """{"taskId":"run-1"}""")
        assertFalse("found: ${result.text()}", result.isError())
        return TaskReport.decode(result.text())
    }

    @Test
    fun aChangeOfScreenshotsKeepsTheTaskAtWorkAndTheComputerFindsItAgain() {
        restartedWith(ToolServerSettings(enabled = true, port = port, screenshots = false), on = port)

        assertEquals(RUN, status(port).taskId)
        assertEquals(emptyList<StopCause>(), computer.run.stops)
    }

    @Test
    fun aChangeOfPortKeepsTheTaskAtWorkAndTheComputerFindsItOnTheNewPort() {
        val next = freePort()
        restartedWith(ToolServerSettings(enabled = true, port = next), on = next)

        assertEquals(RUN, status(next).taskId)
    }

    @Test
    fun theComputerCancelsTheTaskItFindsAgain() {
        restartedWith(ToolServerSettings(enabled = true, port = port, screenshots = false), on = port)

        val cancel = calls.submit<TaskReport> { TaskReport.decode(toolCall(port, TOKEN, TaskTools.CANCEL, ID).text()) }
        awaitUntil("its run told to stop") { computer.run.stops.isNotEmpty() }
        assertEquals(listOf(StopCause.USER), computer.run.stops)
        computer.run.phase.value = Phase.Stopped(StopCause.USER)
        val report = cancel.get(CALL_S, TimeUnit.SECONDS)
        assertEquals(RUN, report.taskId)
        assertEquals(TaskReport.Stop.USER, report.stopCause)
    }

    @Test
    fun turnedOffAndOnAgainTheServerBeforeTurnsTheComputerAway() {
        serving.hold().use {
            store.save(ToolServerSettings(enabled = false, port = port))
            store.save(ToolServerSettings(enabled = true, port = port))
            assertEquals("task_status", 401, answered { toolCallStatus(port, TOKEN, TaskTools.STATUS, ID) })
            assertEquals("task_cancel", 401, answered { toolCallStatus(port, TOKEN, TaskTools.CANCEL, ID) })
            assertEquals("not stopped by the computer", emptyList<StopCause>(), computer.run.stops)
        }
        awaitUntil("a stop asked") { computer.run.stops.isNotEmpty() }
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        assertNull(tasks.find(RUN))
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("listening again") { listeningOn(port) }
    }

    @Test
    fun aNewPairingStillStopsTheTaskAndTheComputerNowPairedFindsNothing() {
        store.pair(digestOf(OTHER))
        awaitUntil("a stop asked") { computer.run.stops.isNotEmpty() }
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("listening again") { listeningOn(port) }

        assertTrue("not found", toolCall(port, OTHER, TaskTools.STATUS, ID).isError())
        assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        assertNull(tasks.find(RUN))
    }

    @Test
    fun unpairedAfterARestartThatKeptItTheTaskStops() {
        restartedWith(ToolServerSettings(enabled = true, port = port, screenshots = false), on = port)

        store.unpair()
        awaitUntil("a stop asked") { computer.run.stops.isNotEmpty() }
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        assertNull(tasks.find(RUN))
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("unpaired") { hub.state.value == ServerState.Unpaired }
        assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
    }

    @Test
    fun turnedOffAfterARestartThatKeptItTheTaskStops() {
        restartedWith(ToolServerSettings(enabled = true, port = port, screenshots = false), on = port)

        store.save(ToolServerSettings(enabled = false, port = port, screenshots = false))
        awaitUntil("a stop asked") { computer.run.stops.isNotEmpty() }
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        assertNull(tasks.find(RUN))
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        awaitUntil("off") { hub.state.value == ServerState.Off && !hub.settling.value }
        assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
    }
}

private val RUN = TaskId("run-1")
private const val ID = """{"taskId":"run-1"}"""
private const val SETTLE_MS = 300L
private const val POLL_MS = 10L
private const val CALL_S = 10L
