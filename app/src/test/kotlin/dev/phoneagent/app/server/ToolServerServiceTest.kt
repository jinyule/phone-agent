package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/** The foreground service that runs the MCP server while its setting is on, and says what it does. */
@RunWith(AndroidJUnit4::class)
class ToolServerServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot()
    private val hub = ToolServerHub(context, store, slot)
    private val port = freePort()
    private var service: ServiceController<ToolServerService>? = null

    @Before
    fun install() {
        ToolServerHub.install(context, hub)
    }

    @After
    fun destroy() {
        service?.destroy()
        awaitUntil("the server closed") { !hub.serving }
    }

    private fun intent(action: String? = null) = Intent(context, ToolServerService::class.java).setAction(action)

    private fun started(action: String? = null): ServiceController<ToolServerService> =
        Robolectric
            .buildService(ToolServerService::class.java, intent(action))
            .create()
            .startCommand(0, 1)
            .also {
                service = it
                shadowOf(Looper.getMainLooper()).idle()
            }

    private fun ServiceController<ToolServerService>.again(action: String) {
        get().onStartCommand(intent(action), 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun shown(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(NotificationIds.TOOL_SERVER)

    private fun text(): String? = shown()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun actions(): List<String> = shown()?.actions.orEmpty().map { it.title.toString() }

    private fun pairedAndOn() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
    }

    private fun listeningText() = context.getString(R.string.toolserver_listening, port)

    private fun pausedText() = context.getString(R.string.toolserver_paused, port)

    private fun turnOff() = context.getString(R.string.toolserver_turn_off)

    private fun pause() = context.getString(R.string.toolserver_pause)

    private fun allow() = context.getString(R.string.toolserver_allow)

    @Test
    fun withTheSettingOffItStopsItself() {
        val service = started()
        awaitUntil("stopped") { shadowOf(service.get()).isStoppedBySelf }
        assertTrue(shadowOf(service.get()).isForegroundStopped)
    }

    @Test
    fun itSaysWhereItListensAndOffersPauseAndTurnOff() {
        pairedAndOn()
        started()
        awaitUntil("listening shown, was ${text()}") { text() == listeningText() }
        assertEquals(listOf(pause(), turnOff()), actions())
        assertEquals(200, status(TOKEN, port))
    }

    @Test
    fun theNotificationOpensTheApp() {
        pairedAndOn()
        started()
        awaitUntil("listening shown") { text() == listeningText() }
        val opened = shadowOf(shown()?.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, opened.component?.className)
    }

    @Test
    fun pausedItOffersAllowAgain() {
        pairedAndOn()
        val service = started()
        awaitUntil("listening shown") { text() == listeningText() }
        runBlocking { requireNotNull(slot.served) { "the computer's tasks are served" }.pause() }
        awaitUntil("paused shown, was ${text()}") { text() == pausedText() }
        assertEquals(listOf(allow(), turnOff()), actions())
        service.again(ToolServerService.ACTION_ALLOW)
        awaitUntil("listening shown again") { text() == listeningText() }
        assertEquals(ServerState.Listening(port, paused = false), hub.state.value)
        assertEquals(listOf(pause(), turnOff()), actions())
    }

    @Test
    fun pauseInTheNotificationPausesTheServedTasks() {
        pairedAndOn()
        val service = started()
        awaitUntil("listening shown") { text() == listeningText() }
        val served = requireNotNull(slot.served) { "the computer's tasks are served" }
        service.again(ToolServerService.ACTION_PAUSE)
        assertEquals("paused once the main looper ran", ServerState.Listening(port, paused = true), hub.state.value)
        assertEquals(pausedText(), text())
        assertSame("still the tasks served", served, slot.served)
        assertEquals(listOf(allow(), turnOff()), actions())
    }

    @Test
    fun turnOffSavesTheSettingOffAndStops() {
        pairedAndOn()
        val service = started()
        awaitUntil("listening shown") { text() == listeningText() }
        service.again(ToolServerService.ACTION_TURN_OFF)
        awaitUntil("stopped") { shadowOf(service.get()).isStoppedBySelf }
        val settings = (store.state.value as ToolServerState.Loaded).settings
        assertEquals(ToolServerSettings(enabled = false, port = port), settings)
        assertNull(status(TOKEN, port))
    }

    @Test
    fun turnOffWithSettingsThatCannotBeReadSavesTheDefaults() {
        pairedAndOn()
        context.filesDir.resolve("toolserver/settings.json").writeText("{ not json")
        store.load()
        val service = started()
        awaitUntil("broken shown") { text() == context.getString(R.string.toolserver_settings_broken) }
        service.again(ToolServerService.ACTION_TURN_OFF)
        awaitUntil("stopped") { shadowOf(service.get()).isStoppedBySelf }
        assertEquals(ToolServerSettings(), (store.state.value as ToolServerState.Loaded).settings)
    }

    @Test
    fun whenTheServiceGoesTheServerCloses() {
        pairedAndOn()
        started()
        awaitUntil("listening shown") { text() == listeningText() }
        service?.destroy()
        service = null
        awaitUntil("closed") { !hub.serving }
        assertEquals(ServerState.Starting, hub.state.value)
        assertNull(status(TOKEN, port))
    }

    @Test
    fun eachStateHasItsText() {
        val shown = ToolServerService.Shown
        assertEquals(ToolServerService.Shown(R.string.toolserver_starting), shown.of(ServerState.Starting))
        assertEquals(ToolServerService.Shown(R.string.toolserver_starting), shown.of(ServerState.Off))
        assertEquals(ToolServerService.Shown(R.string.toolserver_settings_broken), shown.of(ServerState.SettingsBroken))
        assertEquals(ToolServerService.Shown(R.string.toolserver_unpaired), shown.of(ServerState.Unpaired))
        assertEquals(
            ToolServerService.Shown(R.string.toolserver_port_taken, PORT),
            shown.of(ServerState.PortTaken(PORT)),
        )
        assertEquals(
            ToolServerService.Shown(R.string.toolserver_listening, PORT, pause = true),
            shown.of(ServerState.Listening(PORT, paused = false)),
        )
        assertEquals(
            ToolServerService.Shown(R.string.toolserver_paused, PORT, allow = true),
            shown.of(ServerState.Listening(PORT, paused = true)),
        )
    }
}

private const val PORT = 29_470
