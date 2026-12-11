package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A server that starts closing while a task the computer asked for (`task_run`) opens: from the
 * moment the server closes, before its connections have drained and the slot is let go, the task
 * that opens is not followed and gets no command.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class ServerDrainingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)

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
