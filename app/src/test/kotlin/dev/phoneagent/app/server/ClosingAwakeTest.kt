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
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * The server's service going away while a task the computer started works: the service lets go of
 * its lock at once, and the closing holds one of its own until the task's stop is recorded, for
 * [SHUTDOWN_MS] at most.
 */
@RunWith(AndroidJUnit4::class)
class ClosingAwakeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val task = FakeTask()
    private val slot = TaskController(scope) { _, _ -> task.started }

    /** The closing's lock as the test sees it: the timeouts it was held for, and whether it is. */
    private class Awake : KeepAwake {
        val holds = mutableListOf<Long>()
        var held = false

        override fun hold(timeoutMs: Long) {
            holds += timeoutMs
            held = true
        }

        override fun release() {
            held = false
        }
    }

    private val awake = Awake()
    private val parts =
        object : FakeParts() {
            override fun closingAwake(context: Context): KeepAwake = awake
        }
    private val hub =
        ToolServerHub(context, store, slot, Dispatchers.Main.immediate, Dispatchers.Main.immediate, parts)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun end() {
        task.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        idle()
        scope.cancel()
    }

    /** The service, its server listening, and a task the computer started that works. */
    private fun running(): ServiceController<ToolServerService> {
        store.save(ToolServerSettings(enabled = true))
        store.pair(digestOf(TOKEN))
        ToolServerHub.install(context, hub)
        Tasks.install(context, slot)
        val service =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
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
        return service
    }

    @Test
    fun goneWhileATaskTheComputerStartedWorksTheClosingKeepsTheCpuUpUntilItsStopIsRecorded() {
        val service = running()
        assertFalse("nothing held while the server listens", awake.held)

        service.destroy()
        idle()
        assertTrue(hub.settling.value)
        assertEquals(listOf(StopCause.SERVER_CLOSED), task.run.stops)
        assertTrue("held while the stop is waited for", awake.held)
        assertEquals("for the closing's time at most", listOf(SHUTDOWN_MS), awake.holds)

        task.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
        idle()
        assertFalse(hub.settling.value)
        assertFalse("let go once the closing is over", awake.held)
    }
}

private const val TIMEOUT_MS = 2_000L
