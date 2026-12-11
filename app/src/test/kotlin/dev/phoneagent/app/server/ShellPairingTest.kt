package dev.phoneagent.app.server

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/** How the shell pairs a computer with the MCP server, and reads what the server does. */
@RunWith(AndroidJUnit4::class)
class ShellPairingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot()
    private val hub = ToolServerHub(context, store, slot)
    private val pairing = ShellPairing(hub)
    private val serving = Serving(hub)
    private val port = freePort()

    @After
    fun stop() {
        serving.close()
        ShadowBinder.reset()
    }

    private fun shell(
        method: String,
        arg: String? = null,
    ): Bundle = pairing.answer(ShellPairing.SHELL_UID, method, arg)

    private fun serve(): Job = serving.start()

    private fun Bundle.flat(): Map<String, Any?> =
        keySet().associateWith {
            @Suppress("DEPRECATION")
            get(it)
        }

    @Test
    fun onlyTheShellIsAnswered() {
        for (uid in listOf(0, 1000, 10_123, 2001)) {
            for (method in listOf("status", "pair", "unpair", "other")) {
                assertThrows("$method from $uid", SecurityException::class.java) {
                    pairing.answer(uid, method, digestOf(TOKEN))
                }
            }
        }
        assertEquals("nothing was read or written", ToolServerState.Loading, store.state.value)
        assertFalse(context.noBackupFilesDir.resolve("toolserver").exists())
    }

    @Test
    fun beforeAnythingIsSavedTheStatusIsOffOnTheDefaultPortAndUnpaired() {
        assertEquals(
            mapOf("state" to "off", "enabled" to false, "paired" to false, "serving" to false, "port" to 29_470),
            shell("status").flat(),
        )
    }

    @Test
    fun whileNothingServesItAnUnpairedServerIsSaidToBeUnpaired() {
        store.save(ToolServerSettings(enabled = true, port = port))
        assertEquals(
            mapOf("state" to "unpaired", "enabled" to true, "paired" to false, "serving" to false, "port" to port),
            shell("status").flat(),
        )
    }

    @Test
    fun whileNothingServesItAPairedServerIsSaidToBeStarting() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
        assertEquals(
            mapOf("state" to "starting", "enabled" to true, "paired" to true, "serving" to false, "port" to port),
            shell("status").flat(),
        )
    }

    @Test
    fun whileNothingServesItSettingsThatCannotBeReadAreSaidToBe() {
        File(context.filesDir, "toolserver/settings.json").apply { parentFile!!.mkdirs() }.writeText("{ not json")
        store.load()
        assertEquals(
            mapOf("state" to "settings_broken", "enabled" to false, "paired" to false, "serving" to false),
            shell("status").flat(),
        )
    }

    @Test
    fun aServerNoLongerServedWithItsSettingOffIsSaidToBeOff() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
        serve()
        awaitUntil("listening") { hub.state.value is ServerState.Listening }
        serving.close()
        store.save(ToolServerSettings(enabled = false, port = port))
        assertEquals("what the server was left in", ServerState.Starting, hub.state.value)
        assertEquals(
            mapOf("state" to "off", "enabled" to false, "paired" to true, "serving" to false, "port" to port),
            shell("status").flat(),
        )
    }

    @Test
    fun theStatusSaysWhatTheServerDoes() {
        store.save(ToolServerSettings(enabled = true, port = port))
        serve()
        awaitUntil("unpaired") { hub.state.value == ServerState.Unpaired }
        assertEquals(
            mapOf("state" to "unpaired", "enabled" to true, "paired" to false, "serving" to true, "port" to port),
            shell("status").flat(),
        )
        assertEquals(mapOf("result" to "ok"), shell("pair", digestOf(TOKEN)).flat())
        awaitUntil("listening") { hub.state.value is ServerState.Listening }
        assertEquals(
            mapOf("state" to "listening", "enabled" to true, "paired" to true, "serving" to true, "port" to port),
            shell("status").flat(),
        )
        runBlocking { requireNotNull(slot.served).pause() }
        awaitUntil("paused") { hub.state.value == ServerState.Listening(port, paused = true) }
        assertEquals("paused", shell("status").getString("state"))
        store.save(ToolServerSettings(enabled = false, port = port))
        awaitUntil("off") { hub.state.value == ServerState.Off }
        assertEquals(
            mapOf("state" to "off", "enabled" to false, "paired" to true, "serving" to true, "port" to port),
            shell("status").flat(),
        )
    }

    @Test
    fun aTakenPortIsTheOneTheServerTried() {
        ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use {
            store.save(ToolServerSettings(enabled = true, port = port))
            store.pair(digestOf(TOKEN))
            serve()
            awaitUntil("taken") { hub.state.value == ServerState.PortTaken(port) }
            assertEquals(
                mapOf("state" to "port_taken", "enabled" to true, "paired" to true, "serving" to true, "port" to port),
                shell("status").flat(),
            )
        }
    }

    @Test
    fun settingsThatCannotBeReadHaveNoPort() {
        store.pair(digestOf(TOKEN))
        File(context.filesDir, "toolserver/settings.json").apply { parentFile!!.mkdirs() }.writeText("{ not json")
        store.load()
        serve()
        awaitUntil("broken") { hub.state.value == ServerState.SettingsBroken }
        assertEquals(
            mapOf("state" to "settings_broken", "enabled" to false, "paired" to true, "serving" to true),
            shell("status").flat(),
        )
    }

    @Test
    fun pairingKeepsTheDigestAndDoesNotTurnTheServerOn() {
        assertEquals(mapOf("result" to "ok"), shell("pair", digestOf(TOKEN)).flat())
        val loaded = store.state.value as ToolServerState.Loaded
        assertEquals(digestOf(TOKEN), (loaded.pairing as Pairing.Paired).digest)
        assertEquals(false, loaded.settings?.enabled)
    }

    @Test
    fun onlyADigestPairs() {
        store.pair(digestOf(TOKEN))
        for (arg in listOf(
            null,
            "",
            TOKEN,
            digestOf(OTHER).uppercase(),
            digestOf(OTHER) + "\n",
            digestOf(OTHER).drop(1),
        )) {
            assertEquals(arg.toString(), mapOf("result" to "invalid_digest"), shell("pair", arg).flat())
        }
        val loaded = store.state.value as ToolServerState.Loaded
        assertEquals("the pairing is kept", digestOf(TOKEN), (loaded.pairing as Pairing.Paired).digest)
    }

    @Test
    fun unpairingForgetsTheComputer() {
        store.pair(digestOf(TOKEN))
        assertEquals(mapOf("result" to "ok"), shell("unpair").flat())
        assertEquals(Pairing.None, (store.state.value as ToolServerState.Loaded).pairing)
        assertEquals("unpairing twice is no failure", mapOf("result" to "ok"), shell("unpair").flat())
    }

    @Test
    fun aWriteThatFailsIsAnsweredStorage() {
        store.load()
        File(context.noBackupFilesDir, "toolserver").writeText("in the way")
        assertEquals(mapOf("result" to "storage"), shell("pair", digestOf(TOKEN)).flat())
        assertEquals(Pairing.None, (store.state.value as ToolServerState.Loaded).pairing)
    }

    @Test
    fun anUnpairingThatFailsIsAnsweredStorage() {
        store.pair(digestOf(TOKEN))
        val dir = File(context.noBackupFilesDir, "toolserver")
        check(dir.setWritable(false, false)) { "write permission is not enforced here" }
        try {
            assertEquals(mapOf("result" to "storage"), shell("unpair").flat())
        } finally {
            dir.setWritable(true, false)
        }
        assertTrue((store.state.value as ToolServerState.Loaded).pairing is Pairing.Paired)
    }

    @Test
    fun anUnknownMethodIsNamedSo() {
        assertEquals(mapOf("result" to "unknown_method"), shell("enable").flat())
    }

    @Test
    fun theDigestIsNeverLogged() {
        ShadowLog.clear()
        shell("pair", digestOf(TOKEN))
        shell("pair", digestOf(OTHER).uppercase())
        assertThrows(SecurityException::class.java) { pairing.answer(10_123, "pair", digestOf(TOKEN)) }
        val logged = ShadowLog.getLogs().joinToString("\n") { it.msg }
        assertTrue(logged, logged.contains("pair"))
        assertFalse(logged.contains(digestOf(TOKEN)))
        assertFalse(logged.contains(digestOf(OTHER).uppercase()))
    }

    @Test
    fun theProviderAnswersTheShellByItsCallingUid() {
        ToolServerHub.install(context, hub)
        Robolectric.setupContentProvider(ToolServerProvider::class.java, AUTHORITY)
        val uri = Uri.parse("content://$AUTHORITY")
        ShadowBinder.setCallingUid(ShellPairing.SHELL_UID)
        assertEquals("ok", context.contentResolver.call(uri, "pair", digestOf(TOKEN), null)?.getString("result"))
        ShadowBinder.setCallingUid(10_123)
        assertThrows(SecurityException::class.java) { context.contentResolver.call(uri, "unpair", null, null) }
        assertTrue((store.state.value as ToolServerState.Loaded).pairing is Pairing.Paired)
    }

    @Test
    fun theProviderIsForTheShellOnly() {
        @Suppress("DEPRECATION") // Robolectric 4.17 only implements the int-flags overload.
        val info = context.packageManager.resolveContentProvider(AUTHORITY, 0)
        requireNotNull(info) { "no provider for $AUTHORITY" }
        assertEquals(ToolServerProvider::class.java.name, info.name)
        assertTrue(info.exported)
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", info.readPermission)
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", info.writePermission)
    }
}

private const val AUTHORITY = "dev.phoneagent.toolserver"
