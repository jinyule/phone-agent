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
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Duration

/**
 * The server's notification while the computer is paused and the server does not listen (the port
 * taken, no computer paired, the settings unreadable): it says the computer is still paused and
 * offers Allow again; listening, it says paused as it did; with the setting off, nothing more. A
 * pause that could not be saved is said too, until it is.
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
    fun aPauseThatCouldNotBeSavedIsSaidWhateverTheServerDoesButOff() {
        val listening = ServerState.Listening(FAKE_PORT, paused = true)
        val run = TaskView(origin = TaskOrigin.RUN, handed = 1, task = TaskId("test-run"))
        for ((state, view) in listOf(ServerState.PortTaken(FAKE_PORT) to idle, listening to idle, listening to run)) {
            val saved = Shown.of(state, view, paused = true)
            assertFalse(saved.pauseUnsaved)
            assertEquals(
                "$state",
                saved.copy(pauseUnsaved = true),
                Shown.of(state, view, paused = true, unsaved = true),
            )
        }
        assertEquals(
            "allowed again",
            Shown.of(ServerState.Unpaired, idle),
            Shown.of(ServerState.Unpaired, idle, paused = false, unsaved = true),
        )
        assertEquals(
            "turned off",
            Shown.of(ServerState.Off, idle, paused = true),
            Shown.of(ServerState.Off, idle, paused = true, unsaved = true),
        )
    }

    @Test
    fun theServicesNotificationSaysThePauseCouldNotBeSavedUntilItIs() {
        val unsaved = context.getString(R.string.toolserver_pause_unsaved)
        val storage = FullStorage()
        start(storage)
        send(ToolServerService.ACTION_PAUSE)
        val posted = checkNotNull(notification())
        assertEquals(context.getString(R.string.toolserver_paused, FAKE_PORT), text(posted))
        assertEquals(text(posted) + "\n" + unsaved, bigText(posted))
        assertEquals(listOf(allowAgain, turnOff), actions(posted))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertSame("tried again in vain: nothing new to say", posted, notification())
        storage.full = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals(
            "saved, asked for nothing",
            RecordedPause.Recorded(true),
            PauseRecord(context.noBackupFilesDir).read(),
        )
        assertFalse(checkNotNull(notification()).extras.containsKey(Notification.EXTRA_BIG_TEXT))
    }

    @Test
    fun aPauseTheServiceWasNotAskedForIsSaidUnsavedToo() {
        val hub = start(FullStorage())
        taskScope.launch { hub.pause() }
        idle()
        val posted = checkNotNull(notification())
        assertEquals(
            text(posted) + "\n" + context.getString(R.string.toolserver_pause_unsaved),
            bigText(posted),
        )
    }

    @Test
    fun theServicesNotificationOffersAllowAgainWhileThePortIsTakenAndAllowsFromIt() {
        PauseRecord(context.noBackupFilesDir).write(true)
        startWithThePortTaken()
        val posted = checkNotNull(notification()) { "posted" }
        assertEquals(listOf(allowAgain, turnOff), actions(posted))
        assertEquals(context.getString(R.string.toolserver_port_taken, FAKE_PORT), text(posted))
        val big = bigText(posted)
        assertTrue("says still paused: $big", big.endsWith(context.getString(R.string.toolserver_still_paused)))
        send(ToolServerService.ACTION_ALLOW)
        val allowed = checkNotNull(notification())
        assertEquals("allowed: no Allow again", listOf(turnOff), actions(allowed))
        assertFalse(allowed.extras.containsKey(Notification.EXTRA_BIG_TEXT))
        assertEquals(RecordedPause.Recorded(false), PauseRecord(context.noBackupFilesDir).read())
    }

    @Test
    fun notPausedThePortTakenOffersOnlyTurnOff() {
        startWithThePortTaken()
        assertEquals(listOf(turnOff), actions(checkNotNull(notification())))
    }

    /** The parts of a server whose pause cannot be written while [full]. */
    private class FullStorage : FakeParts() {
        var full = true

        override fun pauseRecord(context: Context): PauseRecord =
            object : PauseRecord(context.noBackupFilesDir) {
                override fun write(paused: Boolean) {
                    if (full) throw IOException("test: no space left")
                    super.write(paused)
                }
            }
    }

    private val allowAgain get() = context.getString(R.string.toolserver_allow)
    private val turnOff get() = context.getString(R.string.toolserver_turn_off)

    /** Starts the service with the setting on, a computer paired and its port taken. */
    private fun startWithThePortTaken() {
        val hub =
            start(
                object : FakeParts() {
                    override fun listen(
                        server: ToolServer,
                        scope: CoroutineScope,
                    ): InetSocketAddress = throw IOException("test: the port is taken")
                },
            )
        assertEquals(ServerState.PortTaken(FAKE_PORT), hub.state.value)
    }

    /** Starts the service with the setting on and a computer paired, its server made of [parts]. */
    private fun start(parts: ServerParts): ToolServerHub {
        val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
        store.save(ToolServerSettings(enabled = true, port = FAKE_PORT))
        store.pair(digestOf(TOKEN))
        val phone = FakeTask(id = TaskId("test-phone"))
        val tasks = TaskController(taskScope) { _, _ -> phone.started }
        val hub = ToolServerHub(context, store, tasks, Dispatchers.Main.immediate, Dispatchers.Main.immediate, parts)
        ToolServerHub.install(context, hub)
        Tasks.install(context, tasks)
        service =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
        return hub
    }

    /** The service is sent [action], as from its notification. */
    private fun send(action: String) {
        val intent = Intent(context, ToolServerService::class.java).setAction(action)
        checkNotNull(service).get().onStartCommand(intent, 0, 2)
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun notification(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .singleOrNull { it.channelId == "toolserver" }

    private fun actions(notification: Notification): List<String> =
        notification.actions.orEmpty().map { it.title.toString() }

    private fun bigText(notification: Notification): String =
        notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    private fun text(notification: Notification): String =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
}
