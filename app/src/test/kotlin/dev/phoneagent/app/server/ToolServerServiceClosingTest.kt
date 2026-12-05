package dev.phoneagent.app.server

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager

/**
 * The service while a start of the server closes after the setting is turned off: it stays in the
 * foreground holding its wake lock until the start has closed, then stops.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerServiceClosingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val release = CompletableDeferred<Unit>()
    private var observed = 0
    private val observe =
        FakeTool("phone_observe") { _, _ ->
            observed++
            withContext(NonCancellable) { release.await() }
            ToolResult.ok("test-observed")
        }

    /** Open until the closed server's connections have ended; ended at once unless replaced. */
    private var connections = CompletableDeferred(Unit)

    private val parts =
        object : FakeParts({ app ->
            ClientLauncher { model ->
                app.launch(model)?.let { launch ->
                    launch.copy(
                        setup =
                            launch.setup.copy(
                                files = SessionFiles(InMemoryStoragePort(), StoragePath("test-run")),
                                plan = launch.setup.plan.copy(tools = listOf(observe.def)),
                                registry = ToolRegistry(listOf(observe), ToolGroup.entries),
                                policy = PolicyEngine { _, _, _ -> Verdict.Allow },
                                rules = null,
                            ),
                    )
                }
            }
        }) {
            override suspend fun closed(server: ToolServer) = connections.await()
        }
    private val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasks = TaskController(taskScope) { _, _ -> FakeTask(id = TaskId("test-phone")).started }
    private var served: ServerTasks? = null

    /** The controller, keeping what it is served to hand. */
    private val slot =
        object : SharedTaskSlot by tasks {
            override fun serve(tasks: ExternalTasks?): Job? {
                served = tasks as? ServerTasks
                return this@ToolServerServiceClosingTest.tasks.serve(tasks)
            }
        }
    private val hub = ToolServerHub(context, store, slot, Dispatchers.Main.immediate, Dispatchers.Main.immediate, parts)
    private lateinit var service: ServiceController<ToolServerService>

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun destroy() {
        release.complete(Unit)
        idle()
        service.destroy()
        taskScope.cancel()
    }

    private fun started() {
        store.save(ToolServerSettings(enabled = true, port = FAKE_PORT))
        store.pair(digestOf(TOKEN))
        ToolServerHub.install(context, hub)
        Tasks.install(context, tasks)
        service =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
    }

    @Test
    fun turnedOffWithNoCallItHoldsItsLockUntilTheConnectionsHaveEnded() {
        started()
        val gate = CompletableDeferred<Unit>()
        connections = gate
        val shadow = shadowOf(service.get())
        store.save(ToolServerSettings(enabled = false, port = FAKE_PORT))
        idle()
        assertFalse("no call runs", tasks.view.value.busy)
        assertFalse("not stopped while the server closes", shadow.isStoppedBySelf)
        assertTrue("its lock held while the server closes", ShadowPowerManager.getLatestWakeLock().isHeld)

        gate.complete(Unit)
        idle()
        assertTrue("stopped once the server has closed", shadow.isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun unpairedWithNoCallItHoldsItsLockUntilTheServerHasClosed() {
        started()
        val gate = CompletableDeferred<Unit>()
        connections = gate
        val shadow = shadowOf(service.get())
        store.unpair()
        idle()
        assertEquals(ServerState.Unpaired, hub.state.value)
        assertTrue("closing", hub.settling.value)
        assertFalse("no call runs", tasks.view.value.busy)
        assertTrue("its lock held while the server closes", ShadowPowerManager.getLatestWakeLock().isHeld)

        gate.complete(Unit)
        idle()
        assertFalse("closed", hub.settling.value)
        assertFalse("its lock let go once the server has closed", ShadowPowerManager.getLatestWakeLock().isHeld)
        assertFalse("not stopped: the setting is on", shadow.isStoppedBySelf)
    }

    @Test
    fun turnedOffWhileACallRunsItStaysUntilTheServerHasClosed() {
        started()
        runBlocking { checkNotNull(served).tasks.submit(observeCall(1)) }
        idle()
        assertEquals("the call runs", 1, observed)
        val shadow = shadowOf(service.get())
        val wake = ShadowPowerManager.getLatestWakeLock()

        store.save(ToolServerSettings(enabled = false, port = FAKE_PORT))
        idle()
        assertEquals(ServerState.Off, hub.state.value)
        assertFalse("not stopped while the server closes", shadow.isStoppedBySelf)
        assertFalse("in the foreground while the server closes", shadow.isForegroundStopped)
        assertTrue("its lock held while the server closes", wake.isHeld)

        release.complete(Unit)
        idle()
        assertTrue("stopped once the server has closed", shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        assertFalse(wake.isHeld)
    }
}
