package dev.phoneagent.app.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.setup.PairingSearch
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.core.adb.AdbService
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNsdManager
import java.net.InetAddress
import java.util.concurrent.Executor

/** Discovery as ShadowNsdManager reports it, except that onDiscoveryStarted waits in [starts]. */
@Implements(NsdManager::class)
class LateStartNsdManager : ShadowNsdManager() {
    @Implementation
    override fun discoverServices(
        serviceType: String,
        protocolType: Int,
        listener: NsdManager.DiscoveryListener,
    ) {
        super.discoverServices(serviceType, protocolType, null, { starts += it }, listener)
    }

    companion object {
        val starts = mutableListOf<Runnable>()
    }
}

/**
 * ShadowNsdManager records the discovery listeners, service info callbacks and resolve listeners;
 * the tests answer as the system would, in virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NsdAdbServiceFinderTest {
    private val nsd: NsdManager by lazy {
        ApplicationProvider.getApplicationContext<Context>().getSystemService(NsdManager::class.java)
    }
    private val shadow: ShadowNsdManager by lazy { Shadow.extract(nsd) }
    private val type = AdbService.CONNECT.type

    private fun finder(legacy: Boolean = false) =
        NsdAdbServiceFinder(
            lazyOf(nsd),
            Executor { it.run() },
            NsdConfig(settleMs = SETTLE_MS, resolveTimeoutMs = RESOLVE_MS),
            isLocal = { it.isLoopbackAddress },
            legacyResolve = legacy,
        )

    private fun service(name: String) =
        NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
        }

    private fun TestScope.search(finder: NsdAdbServiceFinder): Deferred<List<Int>> =
        async { finder.findPorts(AdbService.CONNECT, TIMEOUT_MS) }.also { runCurrent() }

    private fun discoveryListeners(): List<NsdManager.DiscoveryListener> = shadow.getDiscoveryListeners(type).orEmpty()

    private fun callbacks(info: NsdServiceInfo): List<NsdManager.ServiceInfoCallback> =
        shadow.getServiceInfoCallbacks(info).orEmpty()

    private fun resolveListeners(info: NsdServiceInfo): List<NsdManager.ResolveListener> =
        shadow.getResolveListeners(info).orEmpty()

    private fun found(vararg services: NsdServiceInfo) {
        val listener = discoveryListeners().single()
        services.forEach(listener::onServiceFound)
    }

    /** [info] resolved, as Android 14's ServiceInfoCallback reports it. */
    private fun resolve(
        info: NsdServiceInfo,
        address: String,
        port: Int,
    ) {
        val resolved =
            service(info.serviceName).apply {
                hostAddresses = listOf(InetAddress.getByName(address))
                this.port = port
            }
        callbacks(info).single().onServiceUpdated(resolved)
    }

    /** [info] resolved, as resolveService reports it before Android 14. */
    private fun legacyResolved(
        info: NsdServiceInfo,
        address: String,
        port: Int,
    ) = service(info.serviceName).apply {
        @Suppress("DEPRECATION") // What resolveService fills in.
        host = InetAddress.getByName(address)
        this.port = port
    }

    @Test
    fun `a service that does not resolve in time is unregistered, and the next one still counts`() =
        runTest {
            val stale = service("adb-stale")
            val real = service("adb-real")
            val ports = search(finder())
            found(stale, real)
            runCurrent()
            assertEquals(1, callbacks(stale).size)
            advanceTimeBy(RESOLVE_MS)
            runCurrent()
            assertEquals(0, callbacks(stale).size)
            resolve(real, "127.0.0.1", 40001)
            advanceTimeBy(SETTLE_MS)
            runCurrent()
            assertTrue(ports.isCompleted)
            assertEquals(listOf(40001), ports.await())
            assertEquals(0, callbacks(real).size)
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())
        }

    @Test
    fun `a service at another device's address gives no port`() =
        runTest {
            val other = service("adb-other")
            val ports = search(finder())
            found(other)
            runCurrent()
            resolve(other, "192.0.2.1", 40002)
            advanceTimeBy(TIMEOUT_MS)
            runCurrent()
            assertEquals(emptyList<Int>(), ports.await())
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())
        }

    @Test
    fun `other devices' service names never reach the log, only how many were skipped`() =
        runTest {
            val names = listOf("adb-R58N12ABCDE-x7Yz1q", "adb-EMULATOR36X6X11X0-Qm3vZp")
            val others = names.map(::service)
            val ports = search(finder())
            found(*others.toTypedArray())
            runCurrent()
            resolve(others[0], "192.0.2.1", 40002)
            runCurrent()
            resolve(others[1], "192.0.2.2", 40003)
            advanceTimeBy(TIMEOUT_MS)
            runCurrent()
            assertEquals(emptyList<Int>(), ports.await())
            val logs = ShadowLog.getLogs()
            val logged = logs.map { "${it.msg} ${it.throwable}" }
            for (name in names) assertFalse(name, logged.any { name in it })
            assertTrue("$logged", logs.any { it.msg == "skipped 2 $type services of other devices" })
        }

    @Test
    fun `after a port the search waits the settle time for more, from the last one`() =
        runTest {
            val first = service("adb-first")
            val second = service("adb-second")
            val ports = search(finder())
            found(first)
            runCurrent()
            resolve(first, "127.0.0.1", 40001)
            advanceTimeBy(SETTLE_MS - 1)
            found(second)
            runCurrent()
            resolve(second, "127.0.0.1", 40002)
            advanceTimeBy(SETTLE_MS - 1)
            runCurrent()
            assertFalse(ports.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(ports.isCompleted)
            assertEquals(listOf(40001, 40002), ports.await())
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())
        }

    @Test
    @Config(shadows = [LateStartNsdManager::class])
    fun `a search that ends before discovery started still stops it`() =
        runTest {
            LateStartNsdManager.starts.clear()
            val ports = search(finder())
            advanceTimeBy(TIMEOUT_MS)
            runCurrent()
            assertEquals(emptyList<Int>(), ports.await())
            assertEquals(1, LateStartNsdManager.starts.size)
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())
            LateStartNsdManager.starts.forEach(Runnable::run)
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())
        }

    @Test
    fun `before Android 14 a resolve that did not answer ends the searches until it calls back`() =
        runTest {
            val finder = finder(legacy = true)
            val stuck = service("adb-stuck")
            val real = service("adb-real")
            val first = search(finder)
            found(stuck, real)
            runCurrent()
            assertEquals(1, resolveListeners(stuck).size)
            advanceTimeBy(RESOLVE_MS)
            runCurrent()
            // Ended at once, with the next service never asked for.
            assertTrue(first.isCompleted)
            assertEquals(emptyList<Int>(), first.await())
            assertEquals(0, resolveListeners(real).size)
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())

            val second = search(finder)
            assertTrue("no discovery while the resolve is out", second.isCompleted)
            assertEquals(emptyList<Int>(), second.await())
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())

            resolveListeners(stuck).single().onResolveFailed(stuck, NsdManager.FAILURE_INTERNAL_ERROR)
            val third = search(finder)
            found(real)
            runCurrent()
            resolveListeners(real).single().onServiceResolved(legacyResolved(real, "127.0.0.1", 40001))
            advanceTimeBy(SETTLE_MS)
            runCurrent()
            assertEquals(listOf(40001), third.await())
        }

    private fun announced(vararg ports: Int): List<PortChange> = ports.map { PortChange.Announced(it) }

    /** Collects [finder]'s port changes into a list, in the background. */
    private fun TestScope.watch(finder: NsdAdbServiceFinder): Pair<MutableList<PortChange>, Job> {
        val seen = mutableListOf<PortChange>()
        val job = backgroundScope.launch { finder.ports(AdbService.CONNECT).collect { seen += it } }
        runCurrent()
        return seen to job
    }

    @Test
    fun `ports go on being found while collected, the latest last, and discovery stops after`() =
        runTest {
            val first = service("adb-first")
            val second = service("adb-second")
            val (seen, job) = watch(finder())
            found(first)
            runCurrent()
            resolve(first, "127.0.0.1", 40001)
            advanceTimeBy(TIMEOUT_MS * 10)
            runCurrent()
            assertEquals(announced(40001), seen)
            assertEquals("still discovering, long after", 1, discoveryListeners().size)
            found(second)
            runCurrent()
            resolve(second, "127.0.0.1", 40002)
            runCurrent()
            found(first)
            runCurrent()
            resolve(first, "127.0.0.1", 40001)
            runCurrent()
            assertEquals(announced(40001, 40002, 40001), seen)
            job.cancel()
            runCurrent()
            assertEquals(emptyList<NsdManager.DiscoveryListener>(), discoveryListeners())
        }

    @Test
    fun `a watched service of another device or one that does not resolve gives no port`() =
        runTest {
            val other = service("adb-other")
            val silent = service("adb-silent")
            val real = service("adb-real")
            val (seen, job) = watch(finder())
            found(other, silent, real)
            runCurrent()
            resolve(other, "192.0.2.1", 40002)
            runCurrent()
            advanceTimeBy(RESOLVE_MS)
            runCurrent()
            assertEquals("the silent one was given up", 0, callbacks(silent).size)
            resolve(real, "127.0.0.1", 40003)
            runCurrent()
            assertEquals(announced(40003), seen)
            job.cancel()
            runCurrent()
            assertTrue(ShadowLog.getLogs().any { it.msg == "skipped 1 $type services of other devices" })
        }

    @Test
    fun `a watch whose discovery cannot start ends`() =
        runTest {
            val ports = async { finder().ports(AdbService.CONNECT).toList() }
            runCurrent()
            discoveryListeners().single().onStartDiscoveryFailed(type, NsdManager.FAILURE_INTERNAL_ERROR)
            runCurrent()
            assertTrue(ports.isCompleted)
            assertEquals(emptyList<PortChange>(), ports.await())
        }

    @Test
    fun `a watched service that is gone withdraws its last port, one not announced withdraws none`() =
        runTest {
            val ours = service("adb-ours")
            val other = service("adb-other")
            val silent = service("adb-silent")
            val (seen, job) = watch(finder())
            found(ours, other, silent)
            runCurrent()
            resolve(ours, "127.0.0.1", 40001)
            runCurrent()
            resolve(other, "192.0.2.1", 40002)
            runCurrent()
            advanceTimeBy(RESOLVE_MS)
            runCurrent()
            discoveryListeners().single().run {
                onServiceLost(other)
                onServiceLost(silent)
                onServiceLost(ours)
            }
            runCurrent()
            found(ours)
            runCurrent()
            resolve(ours, "127.0.0.1", 40003)
            runCurrent()
            discoveryListeners().single().onServiceLost(ours)
            runCurrent()
            discoveryListeners().single().onServiceLost(ours)
            runCurrent()
            val changes =
                announced(40001) + PortChange.Withdrawn(40001) + announced(40003) + PortChange.Withdrawn(40003)
            assertEquals(changes, seen)
            job.cancel()
        }

    @Test
    fun `a search does not resolve a service lost meanwhile`() =
        runTest {
            val ours = service("adb-ours")
            val lost = service("adb-lost")
            val ports = search(finder())
            discoveryListeners().single().onServiceLost(lost)
            found(ours)
            runCurrent()
            assertEquals("only the one found is resolved", 0 to 1, callbacks(lost).size to callbacks(ours).size)
            resolve(ours, "127.0.0.1", 40001)
            advanceTimeBy(SETTLE_MS)
            runCurrent()
            assertEquals(listOf(40001), ports.await())
        }

    @Test
    fun `a pairing search does not pair with the port of a service that is gone`() =
        runTest {
            val gone = service("adb-gone")
            val next = service("adb-next")
            val finder = finder()
            val search =
                PairingSearch(
                    ports = { finder.ports(AdbService.CONNECT) },
                    scope = backgroundScope,
                    config = SetupConfig(),
                    now = { testScheduler.currentTime },
                    ended = {},
                )
            search.extend()
            runCurrent()
            found(gone)
            runCurrent()
            resolve(gone, "127.0.0.1", 40001)
            runCurrent()
            discoveryListeners().single().onServiceLost(gone)
            runCurrent()
            val port = async { search.port() }
            runCurrent()
            assertFalse("the port of the service that is gone is not paired with", port.isCompleted)
            found(next)
            runCurrent()
            resolve(next, "127.0.0.1", 40002)
            runCurrent()
            assertEquals(40002, port.await())
            search.stop()
        }

    @Test
    fun `before Android 14 a watch skips what is found while a resolve has not called back`() =
        runTest {
            val finder = finder(legacy = true)
            val stuck = service("adb-stuck")
            val skipped = service("adb-skipped")
            val later = service("adb-later")
            val (seen, job) = watch(finder)
            found(stuck)
            runCurrent()
            advanceTimeBy(RESOLVE_MS)
            runCurrent()
            found(skipped)
            runCurrent()
            assertEquals("not asked for", 0, resolveListeners(skipped).size)
            resolveListeners(stuck).single().onResolveFailed(stuck, NsdManager.FAILURE_INTERNAL_ERROR)
            found(later)
            runCurrent()
            resolveListeners(later).single().onServiceResolved(legacyResolved(later, "127.0.0.1", 40004))
            runCurrent()
            assertEquals(announced(40004), seen)
            job.cancel()
            assertTrue(ShadowLog.getLogs().any { "skipped a $type service" in it.msg })
        }
}

private const val SETTLE_MS = 400L
private const val RESOLVE_MS = 1_500L
private const val TIMEOUT_MS = 3_000L
