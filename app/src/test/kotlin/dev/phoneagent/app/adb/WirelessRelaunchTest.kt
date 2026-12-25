package dev.phoneagent.app.adb

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.app.setup.assertRows
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.File

/** Wireless debugging turned on launches the helper by itself, without the process starting again. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WirelessRelaunchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val resolver = app.contentResolver

    /** The start-up check comes after everything these tests look at. */
    private val config =
        LaunchConfig(
            orphanResumeMs = LaunchConfig.MAX_WAIT_MS,
            handoffTimeoutMs = 1_000,
            minLaunchIntervalMs = INTERVAL_MS,
        )

    /** Start times of the launches, in virtual ms. */
    private val starts = mutableListOf<Long>()

    /** What the next launches return, in order; then NoHandoff. */
    private val outcomes = ArrayDeque<LaunchOutcome>()

    /** Who is told when the setting changes, until closed. */
    private val watching = mutableListOf<(Boolean?) -> Unit>()

    private fun wireless(on: Boolean?) = watching.toList().forEach { it(on) }

    private fun TestScope.autoLaunch(helper: FakeHelperPort): HelperAutoLaunch {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val launch: suspend () -> LaunchOutcome = {
            starts += testScheduler.currentTime
            outcomes.removeFirstOrNull() ?: LaunchOutcome.NoHandoff(0)
        }
        val watch: ((Boolean?) -> Unit) -> AutoCloseable = { changed ->
            watching += changed
            AutoCloseable { watching -= changed }
        }
        return HelperAutoLaunch(helper, launch, scope, config, watchWireless = watch) { testScheduler.currentTime }
    }

    @Test
    fun `a change to on, or to what cannot be read, launches once unless a helper is connected`() =
        runTest {
            fun launches(
                state: HelperState,
                on: Boolean?,
            ): Int {
                starts.clear()
                watching.clear()
                autoLaunch(FakeHelperPort(state)).start()
                wireless(on)
                runCurrent()
                return starts.size
            }
            assertRows(
                listOf(
                    Triple("on", launches(HelperState.NotConnected, true), 1),
                    Triple("unreadable", launches(HelperState.NotConnected, null), 1),
                    Triple("off", launches(HelperState.NotConnected, false), 0),
                    Triple("on, connected", launches(FakeHelperPort.connected(), true), 0),
                    Triple("unreadable, connected", launches(FakeHelperPort.connected(), null), 0),
                ),
            )
        }

    @Test
    fun `a change with a helper connected asks for no round of launches`() =
        runTest {
            val rounds = MutableStateFlow(0L)
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val watch: ((Boolean?) -> Unit) -> AutoCloseable = { changed ->
                watching += changed
                AutoCloseable {}
            }
            val launch: suspend () -> LaunchOutcome = { LaunchOutcome.AlreadyConnected }
            HelperAutoLaunch(
                FakeHelperPort(FakeHelperPort.connected()),
                launch,
                scope,
                config,
                rounds = rounds,
                watchWireless = watch,
            ) { testScheduler.currentTime }.start()
            assertEquals(1, watching.size)
            wireless(true)
            runCurrent()
            assertEquals(0L, rounds.value)
        }

    @Test
    fun `closing stops watching the setting`() =
        runTest {
            val watch = autoLaunch(FakeHelperPort()).start()
            assertEquals(1, watching.size)
            watch.close()
            assertEquals(0, watching.size)
        }

    @Test
    fun `a launch that found wireless debugging off does not hold up the one that turning it on asks for`() =
        runTest {
            val helper = FakeHelperPort()
            autoLaunch(helper).start()
            outcomes += LaunchOutcome.WirelessDebuggingOff
            helper.set(FakeHelperPort.died())
            advanceTimeBy(2_000)
            wireless(true)
            runCurrent()
            assertEquals(listOf(0L, 2_000L), starts)
        }

    @Test
    fun `after a launch that tried, turning it on waits out the interval`() =
        runTest {
            val helper = FakeHelperPort()
            autoLaunch(helper).start()
            outcomes += LaunchOutcome.Unauthorized
            helper.set(FakeHelperPort.died())
            advanceTimeBy(2_000)
            wireless(true)
            advanceTimeBy(INTERVAL_MS - 2_000)
            assertEquals(listOf(0L), starts)
            runCurrent()
            assertEquals(listOf(0L, INTERVAL_MS), starts)
        }

    @Test
    fun `the setting's changes are passed on as read, until closed`() {
        val seen = mutableListOf<Boolean?>()
        val watch = WirelessDebuggingSetting.watch(resolver) { seen += it }
        setting(1)
        setting(0)
        setting(-1)
        watch.close()
        setting(1)
        assertEquals(listOf(true, false, null), seen)
        assertEquals(0, observers())
    }

    @Test
    fun `an observer the system refuses is logged by its class only, and nothing is watched`() {
        ShadowLog.clear()
        val refuse: (Any) -> Unit = { throw SecurityException("denied for uid 10123 at $SECRET") }
        val thrown =
            runCatching { WirelessDebuggingSetting.watch(resolver, refuse) { error("nothing is watched") }.close() }
                .exceptionOrNull()
        assertNull(thrown)
        val logged = ShadowLog.getLogsForTag("PhoneAgentBuiltinAdb").map { it.msg to it.throwable }
        assertEquals(listOf("cannot watch adb_wifi_enabled: java.lang.SecurityException" to null), logged)
    }

    /** What the process starts, with the phone's own setting: only the adb client is made here. */
    @Test
    fun `the app's automatic launches watch the phone's setting`() =
        runTest {
            val asked = mutableListOf<Boolean?>()
            val record = AdbPairingRecord(app.getSharedPreferences("test_wireless_relaunch", Context.MODE_PRIVATE))
            record.pairingEnded(PairingResult.Paired(PairedDevice("guid")), "fingerprint")
            val adb =
                BuiltinAdb(
                    store = SealedFileKeyStore(lazyOf(File(folder.root, "adbkey.sealed")), NoWrap),
                    record = record,
                    finder = AdbServiceFinder { _, _ -> emptyList() },
                    identityName = "test",
                    scan = { loopbackScan(IntRange.EMPTY) },
                    // Off ends the launch before it searches for a port.
                    wirelessDebugging = { false.also { asked += it } },
                )
            setting(0)
            val watch = HelperAutoLaunch.create(app, adb, StandardTestDispatcher(testScheduler)).start()
            assertEquals(1, observers())
            // The process's helper client may have asked for one already, from an earlier test.
            runCurrent()
            asked.clear()
            setting(1)
            runCurrent()
            assertEquals(1, asked.size)
            watch.close()
            assertEquals(0, observers())
        }

    /** Sets the phone's setting, whose observers are told on this thread. */
    private fun setting(value: Int) {
        Settings.Global.putInt(resolver, WirelessDebuggingSetting.NAME, value)
    }

    private fun observers(): Int = shadowOf(resolver).getContentObservers(WirelessDebuggingSetting.uri).size

    private object NoWrap : KeyWrap {
        override fun seal(plain: ByteArray): ByteArray = plain

        override fun open(sealed: ByteArray): ByteArray = sealed

        override fun forget() = Unit
    }
}

private const val INTERVAL_MS = 10_000L

/** Stands for what a failure's message may hold. */
private const val SECRET = "192.0.2.7:37000"
