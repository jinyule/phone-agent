package dev.phoneagent.app.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.core.adb.AdbEndpoint
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.LocalPortScan
import dev.phoneagent.core.adb.PortSearchConfig
import dev.phoneagent.core.adb.PortSearchResult
import dev.phoneagent.core.adb.PortSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * [BuiltinAdb.search] with the real `AdbConnectPort` and loopback scan, against ports this test holds,
 * each hanging up on every connection at once: every candidate fails at once, as no adbd, whatever
 * else runs on the machine, so the endpoints tried show which sources ran.
 */
@RunWith(RobolectricTestRunner::class)
class BuiltinAdbSearchTest {
    private val prefs =
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(
            "test_builtin_adb_search",
            Context.MODE_PRIVATE,
        )
    private val record = AdbPairingRecord(prefs)
    private val ends = List(3) { HangingUp() }
    private val cached = ends[0].port
    private val announced = ends[1].port
    private val scanned = ends[2].port
    private var finds = 0

    private val adb =
        BuiltinAdb(
            store = MemoryKeyStore(),
            record = record,
            finder =
                AdbServiceFinder { _, _ ->
                    finds++
                    listOf(announced)
                },
            identityName = "test",
            scan = { LocalPortScan({ listOf(PortSearchConfig.LOOPBACK) }, scanned..scanned) },
            wirelessDebugging = { true },
        )

    @After
    fun close() {
        ends.forEach(HangingUp::close)
    }

    private fun search(): PortSearchResult.Failed =
        runBlocking { withTimeout(SEARCH_TIMEOUT_MS) { adb.search() } } as PortSearchResult.Failed

    private fun loopback(port: Int) = AdbEndpoint(PortSearchConfig.LOOPBACK, port)

    @Test
    fun `a port that handed off is tried first`() {
        record.connectionEnded(cached, LaunchOutcome.Launched(4242, PortSource.MDNS))
        val search = search()
        assertEquals(listOf(loopback(cached), loopback(announced)), search.tried)
        assertNotNull(search.scan)
    }

    @Test
    fun `once a launch forgot the port, the next search starts at mDNS and ends with the scan`() {
        record.connectionEnded(cached, LaunchOutcome.Launched(4242, PortSource.MDNS))
        record.connectionEnded(cached, LaunchOutcome.NoHandoff(HANDOFF_MS))
        val search = search()
        assertEquals(listOf(loopback(announced)), search.tried)
        assertEquals(1, finds)
        assertNotNull(search.scan)
    }

    @Test
    fun `a cached port that takes the connection and never answers is forgotten after one search`() {
        // Something posing as adbd holds the cached port and never speaks.
        ServerSocket(0, BACKLOG, InetAddress.getByName(PortSearchConfig.LOOPBACK)).use { silent ->
            record.connectionEnded(silent.localPort, LaunchOutcome.Launched(4242, PortSource.MDNS))
            assertEquals(loopback(silent.localPort), search().tried.first())
            assertNull(record.portCache.load())
            assertEquals(listOf(loopback(announced)), search().tried)
        }
    }

    @Test
    fun `after a search that connected elsewhere the next one starts at mDNS, whatever the launch did`() {
        for (outcome in listOf(LaunchOutcome.AlreadyConnected, LaunchOutcome.NoNonce("the boot count is unknown"))) {
            record.connectionEnded(cached, LaunchOutcome.Launched(4242, PortSource.MDNS))
            // As BuiltinAdb.search after the cached port failed and mDNS connected.
            record.searchEnded(connectedSearch(PortSource.MDNS, announced))
            record.connectionEnded(announced, outcome)
            assertNull("$outcome", record.portCache.load())
            assertEquals("$outcome", listOf(loopback(announced)), search().tried)
        }
    }

    private companion object {
        const val SEARCH_TIMEOUT_MS = 20_000L

        /** Connections the silent port takes without anyone accepting them. */
        const val BACKLOG = 5
        const val HANDOFF_MS = 1_000L
    }
}

/** A loopback port held open that closes each connection as soon as it takes it. */
private class HangingUp : AutoCloseable {
    private val socket = ServerSocket(0, HANGING_UP_BACKLOG, InetAddress.getByName(PortSearchConfig.LOOPBACK))
    val port: Int = socket.localPort
    private val accepting =
        thread(isDaemon = true, name = "hanging-up-$port") {
            while (true) {
                try {
                    socket.accept().close()
                } catch (ignoredAcceptFailure: IOException) {
                    // Once close() closed the socket, accepting ends; any other failure drops one connection.
                    if (socket.isClosed) break
                }
            }
        }

    override fun close() {
        socket.close()
        accepting.join(HANGING_UP_JOIN_MS)
    }
}

/** Connections a [HangingUp] port queues before its thread takes them. */
private const val HANGING_UP_BACKLOG = 16

/** How long closing a [HangingUp] waits for its thread to see the socket closed. */
private const val HANGING_UP_JOIN_MS = 5_000L

/** An identity store in memory. */
private class MemoryKeyStore : AsideKeyStore {
    private var stored: ByteArray? = null

    override fun read(): ByteArray? = stored

    override fun write(pkcs8: ByteArray) {
        stored = pkcs8
    }

    override fun setAside() {
        stored = null
    }

    override fun holdsAny(): Boolean = stored != null

    override fun delete() {
        stored = null
    }
}
