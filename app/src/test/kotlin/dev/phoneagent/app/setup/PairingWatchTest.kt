package dev.phoneagent.app.setup

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.adb.pairingRecordOf
import dev.phoneagent.core.adb.AdbEndpoint
import dev.phoneagent.core.adb.ConnectFailure
import dev.phoneagent.core.adb.ConnectResult
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.core.adb.PortSearchResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.ref.WeakReference

/**
 * The setup watches the pairing record as it watches the system (design §2.4). The preferences tell
 * their listeners on the main thread, which here is the test's own: no Timeout rule, which would
 * run the test on another thread; runTest's own limit bounds each test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PairingWatchTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val config = SetupConfig(keepWatchingMs = 5_000)

    private fun facts(context: Context) =
        AndroidFacts(
            context,
            lazyOf(FakeHelperPort()),
            MutableStateFlow<LaunchReport?>(null),
            MutableStateFlow(0L),
            MutableStateFlow(null),
            idlePairing(),
            noAutoSetup(),
            noSurfaces(),
            config,
            notUnpairing(),
            noKeyLeft(),
        )

    private fun TestScope.monitor(context: Context = app): SetupMonitor =
        SetupMonitor(facts(context), backgroundScope, StandardTestDispatcher(testScheduler), config, {}, { "" })

    /** Starts watching [monitor], past the wait for Wi-Fi, which reads once more by itself. */
    private fun TestScope.watched(monitor: SetupMonitor) {
        backgroundScope.launch { monitor.state.collect {} }
        advanceTimeBy(config.wifiAnswerMs + 1)
        runCurrent()
    }

    private fun paired() = pairingRecordOf(app).pairingEnded(PairingResult.Paired(PairedDevice("guid")), "fingerprint")

    private fun refused() =
        pairingRecordOf(app).searchEnded(
            PortSearchResult.Failed(
                ConnectResult.Failed(ConnectFailure.UNAUTHORIZED, "refused"),
                listOf(AdbEndpoint("127.0.0.1", PORT)),
                null,
            ),
        )

    @Test
    fun `a pairing and a refusal written while the setup is watched show without a refresh`() =
        runTest {
            val monitor = monitor()
            watched(monitor)
            assertEquals(
                NotPairedReason.NEVER_PAIRED,
                monitor.state.value
                    ?.facts
                    ?.notPaired,
            )
            paired()
            runCurrent()
            assertNull(
                monitor.state.value
                    ?.facts
                    ?.notPaired,
            )
            refused()
            runCurrent()
            assertEquals(
                1,
                monitor.state.value
                    ?.facts
                    ?.refusals,
            )
        }

    @Test
    fun `the record's listener goes with the last watcher, and coming back quickly adds none`() =
        runTest {
            val counting = CountingContext(app)
            val monitor = monitor(counting)
            var watcher = backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(1, counting.listeners.size)
            repeat(BACK_AND_FORTH) {
                watcher.cancel()
                advanceTimeBy(config.keepWatchingMs - 1)
                runCurrent()
                assertEquals(1, counting.listeners.size)
                watcher = backgroundScope.launch { monitor.state.collect {} }
                runCurrent()
                assertEquals(1, counting.listeners.size)
            }
            watcher.cancel()
            advanceTimeBy(config.keepWatchingMs)
            runCurrent()
            assertEquals(0, counting.listeners.size)
        }

    @Test
    fun `the listener outlives a garbage collection, though the preferences hold it weakly`() =
        runTest {
            val monitor = monitor()
            watched(monitor)
            collectGarbage()
            paired()
            runCurrent()
            assertNull(
                monitor.state.value
                    ?.facts
                    ?.notPaired,
            )
        }

    /** Runs the collector until an object only weakly reachable is gone. */
    @Suppress("ExplicitGarbageCollectionCall") // What is only weakly held must be gone for the test to mean anything.
    private fun collectGarbage() {
        val sentinel = WeakReference(Any())
        var tries = 0
        while (sentinel.get() != null && tries++ < GC_TRIES) System.gc()
        assertNull("no garbage collection happened", sentinel.get())
    }
}

private const val PORT = 37_000
private const val BACK_AND_FORTH = 3
private const val GC_TRIES = 20
