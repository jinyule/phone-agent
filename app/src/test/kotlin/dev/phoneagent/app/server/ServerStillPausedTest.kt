package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.server.ToolServerService.Shown
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.http.ToolServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.io.IOException
import java.net.InetSocketAddress

/**
 * The server's notification while the computer is paused and the server does not listen (the port
 * taken, no computer paired, the settings unreadable): it says the computer is still paused and
 * offers Allow again; listening, it says paused as it did; with the setting off, nothing more.
 */
@RunWith(AndroidJUnit4::class)
class ServerStillPausedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var service: ServiceController<ToolServerService>? = null

    @After
    fun destroy() {
        service?.destroy()
        taskScope.cancel()
    }

    private val idle = TaskView()
    private val stillPausedOffer = Shown(R.string.toolserver_port_taken, FAKE_PORT, allow = true, stillPaused = true)

    @Test
    fun pausedWhileTheServerDoesNotListenItSaysSoAndOffersAllowAgain() {
        assertEquals(stillPausedOffer, Shown.of(ServerState.PortTaken(FAKE_PORT), idle, paused = true))
        assertEquals(
            Shown(R.string.toolserver_unpaired, allow = true, stillPaused = true),
            Shown.of(ServerState.Unpaired, idle, paused = true),
        )
        assertEquals(
            Shown(R.string.toolserver_settings_broken, allow = true, stillPaused = true),
            Shown.of(ServerState.SettingsBroken, idle, paused = true),
        )
        assertEquals(
            Shown(R.string.toolserver_starting, allow = true, stillPaused = true),
            Shown.of(ServerState.Starting, idle, paused = true),
        )
    }

    @Test
    fun notPausedItSaysWhatTheServerDoesAlone() {
        assertEquals(
            Shown(R.string.toolserver_port_taken, FAKE_PORT),
            Shown.of(ServerState.PortTaken(FAKE_PORT), idle),
        )
        assertEquals(Shown(R.string.toolserver_unpaired), Shown.of(ServerState.Unpaired, idle, paused = false))
    }

    @Test
    fun turnedOffOrListeningItSaysNoMore() {
        assertEquals(Shown(R.string.toolserver_closing), Shown.of(ServerState.Off, idle, paused = true))
        val listening = ServerState.Listening(FAKE_PORT, paused = true)
        assertEquals(
            Shown(R.string.toolserver_paused, FAKE_PORT, allow = true),
            Shown.of(listening, idle, paused = true),
        )
        val run = TaskView(origin = TaskOrigin.RUN, handed = 1, task = TaskId("test-run"))
        assertEquals(Shown(R.string.toolserver_task_stopping), Shown.of(listening, run, paused = true))
    }

    @Test
    fun theServicesNotificationOffersAllowAgainWhileThePortIsTakenAndAllowsFromIt() {
        PauseRecord(context.noBackupFilesDir).write(true)
        start()
        val posted = checkNotNull(notification()) { "posted" }
        assertEquals(listOf(allowAgain, turnOff), actions(posted))
        assertEquals(context.getString(R.string.toolserver_port_taken, FAKE_PORT), text(posted))
        val big = posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue("says still paused: $big", big.endsWith(context.getString(R.string.toolserver_still_paused)))
        val allow = Intent(context, ToolServerService::class.java).setAction(ToolServerService.ACTION_ALLOW)
        checkNotNull(service).get().onStartCommand(allow, 0, 2)
        idle()
        val allowed = checkNotNull(notification())
        assertEquals("allowed: no Allow again", listOf(turnOff), actions(allowed))
        assertFalse(allowed.extras.containsKey(Notification.EXTRA_BIG_TEXT))
        assertEquals(RecordedPause.Recorded(false), PauseRecord(context.noBackupFilesDir).read())
    }

    @Test
    fun notPausedThePortTakenOffersOnlyTurnOff() {
        start()
        assertEquals(listOf(turnOff), actions(checkNotNull(notification())))
    }

    private val allowAgain get() = context.getString(R.string.toolserver_allow)
    private val turnOff get() = context.getString(R.string.toolserver_turn_off)

    /** Starts the service with the setting on, a computer paired and its port taken. */
    private fun start() {
        val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
        store.save(ToolServerSettings(enabled = true, port = FAKE_PORT))
        store.pair(digestOf(TOKEN))
        val phone = FakeTask(id = TaskId("test-phone"))
        val tasks = TaskController(taskScope) { _, _ -> phone.started }
        val taken =
            object : FakeParts() {
                override fun listen(
                    server: ToolServer,
                    scope: CoroutineScope,
                ): InetSocketAddress = throw IOException("test: the port is taken")
            }
        val hub = ToolServerHub(context, store, tasks, Dispatchers.Main.immediate, Dispatchers.Main.immediate, taken)
        ToolServerHub.install(context, hub)
        Tasks.install(context, tasks)
        service =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
        assertEquals(ServerState.PortTaken(FAKE_PORT), hub.state.value)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun notification(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .singleOrNull { it.channelId == "toolserver" }

    private fun actions(notification: Notification): List<String> =
        notification.actions.orEmpty().map { it.title.toString() }

    private fun text(notification: Notification): String =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
}
