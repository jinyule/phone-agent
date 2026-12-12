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
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * While a server drains its connections, an opening task gets no command and a second serve
 * waits for the first server to release the slot.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class ServerDrainingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)

    @Test
    fun aSecondServeWaitsForTheFirstToDrainAndReleaseTheSlot() =
        runTest(timeout = 10.seconds) {
            store.save(ToolServerSettings(enabled = true))
            store.pair(digestOf(TOKEN))
            val lane = StandardTestDispatcher(testScheduler)
            val bindings = mutableListOf<ExternalTasks?>()
            val slot =
                object : SharedTaskSlot by RecordingSlot() {
                    override fun serve(
                        tasks: ExternalTasks?,
                        computer: Any?,
                    ): Job? {
                        bindings += tasks
                        return null
                    }
                }
            val draining = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            val parts =
                object : FakeParts() {
                    override suspend fun closed(server: ToolServer) {
                        draining.complete(Unit)
                        drained.await()
                    }
                }
            val hub = ToolServerHub(context, store, slot, lane, lane, parts)
            val first = launch(lane) { hub.serve() }
            val second = launch(lane, start = CoroutineStart.LAZY) { hub.serve() }
            try {
                runCurrent()
                assertEquals("the first starts listening", 1, parts.starts)
                val firstBinding = bindings.singleOrNull()
                assertNotNull("the first binds the slot", firstBinding)

                second.start()
                runCurrent()
                assertEquals("the first alone starts listening", 1, parts.starts)
                assertEquals("the second waits without changing the slot", listOf(firstBinding), bindings)

                first.cancel()
                runCurrent()
                assertTrue("the first is draining its connections", draining.isCompleted)
                assertEquals("the second waits while the first drains", 1, parts.starts)
                assertEquals("the first keeps the slot while it drains", listOf(firstBinding), bindings)

                drained.complete(Unit)
                runCurrent()
                assertTrue("the first finished closing", first.isCompleted)
                assertEquals("the second now listens", 2, parts.starts)
                val secondBinding = bindings.lastOrNull()
                assertNotNull("the second binds the slot", secondBinding)
                assertNotSame(firstBinding, secondBinding)
                assertEquals(listOf(firstBinding, null, secondBinding), bindings)

                second.cancel()
                runCurrent()
                assertTrue("the second finished closing", second.isCompleted)
                assertEquals(listOf(firstBinding, null, secondBinding, null), bindings)
            } finally {
                drained.complete(Unit)
                first.cancelAndJoin()
                second.cancelAndJoin()
            }
        }

    @Test
    fun aTaskOpeningAsTheServerClosesGetsNoCommandWhileTheConnectionsDrain() =
        runTest(timeout = 10.seconds) {
            store.save(ToolServerSettings(enabled = true))
            store.pair(digestOf(TOKEN))
            val lane = StandardTestDispatcher(testScheduler)
            val task = FakeTask()
            val opening = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            val slot =
                TaskController(backgroundScope) { _, _ ->
                    opening.await()
                    task.started
                }
            var serverClosed = false
            val parts =
                object : FakeParts() {
                    override fun close(server: ToolServer) {
                        serverClosed = true
                    }

                    override suspend fun closed(server: ToolServer) = drained.await()
                }
            val hub = ToolServerHub(context, store, slot, lane, lane, parts)
            val serving = launch(lane) { hub.serve() }
            try {
                runCurrent()
                assertEquals(ServerState.Listening(FAKE_PORT, paused = false), hub.state.value)
                val call = async { slot.run("open settings", TaskOptions(unattended = true)) }
                runCurrent()
                assertTrue("opening", slot.view.value.starting)

                store.save(ToolServerSettings(enabled = false))
                runCurrent()
                assertTrue("the server closed, its connections drain", serverClosed && hub.settling.value)
                opening.complete(Unit)
                runCurrent()
                assertTrue(call.getCompleted() is RunStart.Started)
                assertEquals("its command is not handed", emptyList<String>(), task.run.followups)
                assertNull("not followed", slot.find(task.id))
                assertEquals(listOf(StopCause.SERVER_CLOSED), task.run.stops)
            } finally {
                opening.complete(Unit)
                drained.complete(Unit)
                task.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
                runCurrent()
                serving.cancelAndJoin()
            }
        }
}
