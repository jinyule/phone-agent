package dev.phoneagent.app.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.server.RecordingSlot
import dev.phoneagent.app.server.ServerState
import dev.phoneagent.app.server.Serving
import dev.phoneagent.app.server.TOKEN
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerStore
import dev.phoneagent.app.server.awaitUntil
import dev.phoneagent.app.server.digestOf
import dev.phoneagent.app.server.freePort
import dev.phoneagent.core.adb.LocalPortScan
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket

/** The search for adbd on loopback skips the port the app's MCP server listens on, and only that one. */
@RunWith(AndroidJUnit4::class)
class AppScanTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val hub = ToolServerHub(context, store, RecordingSlot())
    private val serving = Serving(hub)
    private val port = freePort()

    @Before
    fun install() {
        ToolServerHub.install(context, hub)
    }

    @After
    fun stop() {
        serving.close()
    }

    /** The ports a scan of [port] alone found open. */
    private fun opened(scan: (IntRange) -> LocalPortScan): Int =
        runBlocking { scan(port..port).scan(emptySet()) }.openPorts

    private fun listen() {
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
        serving.start()
        awaitUntil("listening") { hub.state.value == ServerState.Listening(port, paused = false) }
    }

    @Test
    fun thePortTheServerListensOnIsSkipped() {
        listen()
        assertEquals(setOf(port), hub.ownPorts())
        assertEquals("a scan that does not skip it finds it open", 1, opened { range -> loopbackScan(range) })
        assertEquals(0, opened { range -> appScan(context, range) })
    }

    @Test
    fun withTheServerOffNoPortIsSkipped() {
        ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use {
            assertEquals(emptySet<Int>(), hub.ownPorts())
            assertEquals(1, opened { range -> appScan(context, range) })
        }
    }

    @Test
    fun aClosedServerNoLongerSkipsItsPort() {
        listen()
        store.save(ToolServerSettings(enabled = false, port = port))
        awaitUntil("off") { hub.state.value == ServerState.Off }
        assertEquals(emptySet<Int>(), hub.ownPorts())
    }

    @Test
    fun aPortTakenByAnotherAppIsNotSkipped() {
        ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use {
            store.save(ToolServerSettings(enabled = true, port = port))
            store.pair(digestOf(TOKEN))
            serving.start()
            awaitUntil("taken") { hub.state.value == ServerState.PortTaken(port) }
            assertEquals(emptySet<Int>(), hub.ownPorts())
            assertEquals(1, opened { range -> appScan(context, range) })
        }
    }
}
