package dev.phoneagent.app.debug

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.server.Confirm
import dev.phoneagent.app.server.RecordingSlot
import dev.phoneagent.app.server.ServerState
import dev.phoneagent.app.server.Serving
import dev.phoneagent.app.server.TOKEN
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerState
import dev.phoneagent.app.server.ToolServerStore
import dev.phoneagent.app.server.awaitUntil
import dev.phoneagent.app.server.digestOf
import dev.phoneagent.app.server.freePort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowBinder
import java.io.File

/** What the debug build's server switches change and read back, called by the shell. */
@RunWith(AndroidJUnit4::class)
class DebugToolServerSwitchTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val hub = ToolServerHub(context, store, RecordingSlot())
    private val serving = Serving(hub)

    @Before
    fun install() {
        ToolServerHub.install(context, hub)
        Robolectric.setupContentProvider(DebugToolServerProvider::class.java, DEBUG_SERVER_AUTHORITY)
        ShadowBinder.setCallingUid(SHELL)
    }

    @After
    fun stop() {
        serving.close()
        ShadowBinder.reset()
    }

    private fun call(
        method: String,
        arg: String? = null,
    ): Map<String, Any?> = context.callDebugServer(method, arg)

    private fun settings(): ToolServerSettings? = (store.state.value as ToolServerState.Loaded).settings

    @Test
    fun enablingWithTheServiceNotRunningAsksForTheUi() {
        assertEquals(mapOf("result" to "ok", "needs_ui" to true), call("enable"))
        assertEquals(ToolServerSettings(enabled = true), settings())
        assertEquals(mapOf("result" to "ok"), call("disable"))
        assertEquals(ToolServerSettings(enabled = false), settings())
    }

    @Test
    fun enablingWhileServedNeedsNoUi() {
        store.save(ToolServerSettings(enabled = false, port = freePort()))
        serving.start()
        awaitUntil("off") { hub.state.value == ServerState.Off }
        assertEquals(mapOf("result" to "ok"), call("enable"))
        awaitUntil("unpaired") { hub.state.value == ServerState.Unpaired }
    }

    @Test
    fun theConfirmationIsWaitOrRefuse() {
        assertEquals(mapOf("result" to "ok"), call("confirm", "refuse"))
        assertEquals(Confirm.REFUSE, settings()?.confirm)
        assertEquals(mapOf("result" to "ok"), call("confirm", "wait"))
        assertEquals(Confirm.ON_PHONE, settings()?.confirm)
        for (arg in listOf(null, "", "REFUSE", "on_phone", "ask")) {
            assertEquals(arg.toString(), mapOf("result" to "invalid_arg"), call("confirm", arg))
        }
        assertEquals(Confirm.ON_PHONE, settings()?.confirm)
    }

    @Test
    fun theSettingsAreReadBack() {
        val confirm = Confirm.REFUSE
        store.save(ToolServerSettings(enabled = true, port = PORT, confirm = confirm, screenshots = false))
        store.pair(digestOf(TOKEN))
        assertEquals(
            mapOf(
                "state" to "starting",
                "enabled" to true,
                "port" to PORT,
                "confirm" to "refuse",
                "screenshots" to false,
                "paired" to true,
                "serving" to false,
            ),
            call("settings"),
        )
    }

    @Test
    fun settingsThatCannotBeReadAnswerOnlyTheStateAndThePairing() {
        File(context.filesDir, "toolserver").mkdirs()
        File(context.filesDir, "toolserver/settings.json").writeText("{ not json")
        assertEquals(mapOf("state" to "settings_broken", "paired" to false, "serving" to false), call("settings"))
        assertEquals("a change saves the defaults with it", mapOf("result" to "ok"), call("confirm", "refuse"))
        assertEquals(ToolServerSettings(confirm = Confirm.REFUSE), settings())
    }

    @Test
    fun aWriteThatFailsIsAnsweredStorageAndNeedsNoUi() {
        store.load()
        File(context.filesDir, "toolserver").writeText("in the way")
        assertEquals(mapOf("result" to "storage"), call("enable"))
        assertEquals(ToolServerSettings(), settings())
    }
}

private const val SHELL = 2000
private const val PORT = 29_471
