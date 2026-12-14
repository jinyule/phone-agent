package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetSocketAddress

/**
 * Where the hub stops a task the computer started, on virtual time with no socket: in the closing
 * of a start when the store asks for anything but a start anew for the same computer, the closing
 * told once; and, for a task kept for a start anew, wherever that start does not take it up (the
 * store changed again meanwhile, its port taken, the service gone), each waited for before the hub
 * goes on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class KeptRunTaskClosingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val computer = FakeTask(id = RUN)
    private var startGate: CompletableDeferred<Unit>? = null
    private val parts = Parts()
    private lateinit var tasks: TaskController
    private lateinit var hub: ToolServerHub

    /** What the closing start does as it keeps the task for the next ([SharedTaskSlot.serve] naming a computer). */
    private var onKept: () -> Unit = {}

    /** The slot's calls that name no computer, after the first start served its tasks. */
    private var unnamed = 0

    /** Whether the closing was told, each time it changed ([ToolServerHub.settling]), from the first. */
    private val settling = mutableListOf<Boolean>()

    /** What the server's service is told: [ToolServerHub.state] with [ToolServerHub.settling], as either changes. */
    private val told = mutableListOf<Pair<ServerState, Boolean>>()

    private inner class Parts : FakeParts() {
        /** Whether binding fails, as for a port another app holds. */
        var taken = false

        /** The closing's wake lock. */
        val awake = RecordedAwake()

        override fun closingAwake(context: Context): KeepAwake = awake

        override fun listen(
            server: ToolServer,
            scope: CoroutineScope,
        ): InetSocketAddress = if (taken) throw IOException("test: taken") else super.listen(server, scope)

        override suspend fun closed(server: ToolServer) = Unit
    }

    /** [tasks] as the hub's slot, telling [onKept] as a closing start keeps the task. */
    private fun slot(): SharedTaskSlot =
        object : SharedTaskSlot by tasks {
            override fun serve(
                tasks: ExternalTasks?,
                computer: Any?,
            ): Job? {
                val job = this@KeptRunTaskClosingTest.tasks.serve(tasks, computer)
                if (computer == null) unnamed++
                if (tasks == null && computer != null) onKept()
                return job
            }
        }

    /** Serves a paired server, a task the computer started at work; the caller cancels the job. */
    private fun TestScope.serving(): Job {
        store.save(ToolServerSettings(enabled = true))
        store.pair(digestOf(TOKEN))
        tasks =
            TaskController(backgroundScope) { _, _ ->
                startGate?.await()
                computer.started
            }
        val lane = StandardTestDispatcher(testScheduler)
        hub = ToolServerHub(context, store, slot(), lane, lane, parts)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.settling.collect {
                settling += it
                told += hub.state.value to it
            }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.state.collect { told += it to hub.settling.value }
        }
        val serving = launch(lane) { hub.serve() }
        runCurrent()
        assertTrue(listening())
        if (startGate == null) started()
        unnamed = 0
        return serving
    }

    private fun TestScope.started() {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        assertTrue(call.getCompleted() is RunStart.Started)
        assertTrue("at work", tasks.view.value.busy)
    }

    private fun listening() = hub.state.value == ServerState.Listening(FAKE_PORT, paused = false)

    /** Saves a change of screenshots only: the server starts anew for the same computer. */
    private fun restart() = store.save(ToolServerSettings(enabled = true, screenshots = false))

    /** Asserts the task's run was told to stop as the server closed, and lets it record that stop. */
    private fun TestScope.stoppedAsClosed() {
        assertEquals(listOf(StopCause.SERVER_CLOSED), computer.run.stops)
        assertNull("found no more", tasks.find(RUN))
        computer.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        runCurrent()
        assertEquals("the phone's own", TaskOrigin.CHAT, tasks.view.value.origin)
    }

    @Test
    fun turnedOffTheClosingStopsTheTaskAndIsToldOnce() =
        runTest {
            val serving = serving()

            store.save(ToolServerSettings(enabled = false))
            runCurrent()
            assertTrue("closing", hub.settling.value)
            stoppedAsClosed()
            assertEquals(ServerState.Off, hub.state.value)
            assertEquals("told closing once", listOf(false, true, false), settling)
            serving.cancel()
        }

    @Test
    fun anotherComputerPairedTheClosingStopsTheTaskAndIsToldOnce() =
        runTest {
            val serving = serving()

            store.pair(digestOf(OTHER))
            runCurrent()
            assertTrue("closing", hub.settling.value)
            assertFalse(listening())
            stoppedAsClosed()
            assertTrue(listening())
            assertEquals("told closing once", listOf(false, true, false), settling)
            serving.cancel()
        }

    @Test
    fun theServiceGoneTheClosingStopsTheTaskAndIsToldOnce() =
        runTest {
            val serving = serving()

            serving.cancel()
            runCurrent()
            assertTrue("still serving", hub.serving)
            stoppedAsClosed()
            assertFalse(hub.serving)
            assertEquals("told closing once", listOf(false, true, false), settling)
        }

    @Test
    fun turnedOffAsTheRestartKeptTheTaskItIsStoppedBeforeTheServerIsOff() =
        runTest {
            val serving = serving()
            onKept = { store.save(ToolServerSettings(enabled = false, screenshots = false)) }

            restart()
            runCurrent()
            assertTrue("waiting for its stop", hub.settling.value)
            assertTrue("held awake meanwhile", parts.awake.held)
            assertEquals("not let go since the closing", 0, parts.awake.releases)
            assertEquals("for the closing's time", SHUTDOWN_MS, parts.awake.holds.last())
            assertNotEquals("not told off before the stop", ServerState.Off, hub.state.value)
            assertFalse("never off and settled before the stop: $told", ServerState.Off to false in told)
            stoppedAsClosed()
            assertFalse(hub.settling.value)
            assertFalse("let go", parts.awake.held)
            assertEquals(ServerState.Off, hub.state.value)
            serving.cancel()
            runCurrent()
            assertEquals("let go once", 1, unnamed)
        }

    @Test
    fun anotherComputerPairedAsTheRestartKeptTheTaskItIsStoppedBeforeTheNextListens() =
        runTest {
            val serving = serving()
            onKept = { store.pair(digestOf(OTHER)) }

            restart()
            runCurrent()
            assertFalse("not listening before the stop", listening())
            assertEquals(1, parts.starts)
            stoppedAsClosed()
            assertTrue(listening())
            serving.cancel()
        }

    @Test
    fun aRestartOntoAPortTakenStopsTheTaskBeforeTellingIt() =
        runTest {
            val serving = serving()
            parts.taken = true

            restart()
            runCurrent()
            assertNotEquals("not told before the stop", ServerState.PortTaken(FAKE_PORT), hub.state.value)
            assertTrue("waiting for its stop", hub.settling.value)
            assertTrue("held awake meanwhile", parts.awake.held)
            stoppedAsClosed()
            assertFalse(hub.settling.value)
            assertFalse("let go", parts.awake.held)
            assertEquals(ServerState.PortTaken(FAKE_PORT), hub.state.value)
            serving.cancel()
        }

    @Test
    fun theServiceGoneAsTheRestartKeptTheTaskItIsStoppedBeforeTheServerEnds() =
        runTest {
            val serving = serving()
            onKept = { serving.cancel() }

            restart()
            runCurrent()
            assertTrue("still serving", hub.serving)
            stoppedAsClosed()
            assertFalse(hub.serving)
        }

    @Test
    fun theTaskKeptIsNotStoppedAgainWhenTheServerLaterTurnsOff() =
        runTest {
            val serving = serving()
            restart()
            runCurrent()
            assertTrue("listening again", listening())
            assertEquals(emptyList<StopCause>(), computer.run.stops)
            assertEquals(RUN, tasks.find(RUN)?.id)
            assertFalse("the closing is over once the task is taken up", hub.settling.value)
            assertFalse("let go", parts.awake.held)

            store.save(ToolServerSettings(enabled = false, screenshots = false))
            runCurrent()
            stoppedAsClosed()
            assertEquals(ServerState.Off, hub.state.value)
            serving.cancel()
            runCurrent()
            assertEquals("let go by the closing alone", 1, unnamed)
        }

    @Test
    fun theUsersStopAsTheRestartKeptTheTaskMakesItThePhonesOwn() =
        runTest {
            val serving = serving()
            onKept = { tasks.stop() }

            restart()
            runCurrent()
            assertTrue(listening())
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertNull("the next server does not find it", tasks.find(RUN))
            assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
            serving.cancel()
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
        }

    @Test
    fun aTaskOpeningAsTheServerRestartsIsStoppedAndNotKept() =
        runTest {
            startGate = CompletableDeferred()
            val serving = serving()
            val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertTrue("opening", tasks.view.value.starting)

            restart()
            runCurrent()
            assertTrue("closing", hub.settling.value)
            startGate?.complete(Unit)
            runCurrent()
            assertTrue(call.getCompleted() is RunStart.Started)
            assertEquals("its command is not handed", emptyList<String>(), computer.run.followups)
            stoppedAsClosed()
            assertTrue(listening())
            serving.cancel()
        }
}

private val RUN = TaskId("run-1")
