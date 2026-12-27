package dev.phoneagent.app.adb

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.setup.assertRows
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingFailure
import dev.phoneagent.core.adb.PairingResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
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
import java.io.File

/** The user stops the automatic launches: none by itself, in this process or a later one, until they go on. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LaunchesStoppedTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The record as this process has it; [later] as one after it does. */
    private val record = AdbPairingRecord(prefs).also(::pair)
    private val config =
        LaunchConfig(orphanResumeMs = ORPHAN_MS, handoffTimeoutMs = 1_000, minLaunchIntervalMs = INTERVAL_MS)

    private fun later() = AdbPairingRecord(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    private fun pair(record: AdbPairingRecord) =
        record.pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), "fingerprint")

    /** One process of the app: its helper, its slot, and who is told as wireless debugging changes. */
    private inner class Process(
        private val scope: TestScope,
        private val record: AdbPairingRecord,
    ) {
        val helper = FakeHelperPort(FakeHelperPort.connected())
        val slot = AutoLaunchSlot()
        val watching = mutableListOf<(Boolean?) -> Unit>()
        var launches = 0

        fun start(launch: suspend () -> LaunchOutcome = { LaunchOutcome.NoHandoff(0) }): Boolean =
            startIfAllowed(slot, record) {
                HelperAutoLaunch(
                    helper,
                    {
                        launches++
                        launch()
                    },
                    CoroutineScope(SupervisorJob() + StandardTestDispatcher(scope.testScheduler)),
                    config,
                    watchWireless = { changed ->
                        watching += changed
                        AutoCloseable {}
                    },
                ) { scope.testScheduler.currentTime }
            }

        suspend fun stop() = stopLaunches(slot, record) {}
    }

    /**
     * How many launches each thing that has one made comes to, the launches [stopped] or not before
     * it: a new process, the helper's death, and wireless debugging turned on.
     */
    private suspend fun TestScope.launchesAfterEach(stopped: Boolean): List<Pair<String, Int>> {
        val process = Process(this, record)
        assertTrue(process.start())
        val listeners = process.helper.listeners.toList()
        if (stopped) process.stop()

        val next = Process(this, later())
        next.helper.set(FakeHelperPort.died())
        next.start()
        advanceTimeBy(ORPHAN_MS + 1)

        listeners.forEach { it(FakeHelperPort.died()) }
        process.helper.set(FakeHelperPort.died())
        runCurrent()
        val died = process.launches

        advanceTimeBy(INTERVAL_MS)
        process.watching.forEach { it(true) }
        runCurrent()
        return listOf(
            "a new process" to next.launches,
            "the helper died" to died,
            "wireless debugging on" to process.launches - died,
        )
    }

    @Test
    fun `stopped, neither a new process, the helper's death nor wireless debugging launches`() =
        runTest {
            val launches = launchesAfterEach(stopped = true)
            assertRows(launches.map { (label, count) -> Triple(label, count, 0) })
        }

    @Test
    fun `never stopped, each of them launches`() =
        runTest {
            val launches = launchesAfterEach(stopped = false)
            assertRows(launches.map { (label, count) -> Triple(label, count > 0, true) })
        }

    @Test
    fun `they go on once the user lets them, or pairs again`() =
        runTest {
            val rows =
                listOf<Pair<String, () -> Unit>>(
                    "let go on" to { assertTrue(later().resumeLaunches()) },
                    "paired again" to { pair(later()) },
                ).map { (label, resume) ->
                    val process = Process(this, record)
                    process.start()
                    process.stop()
                    val refused = process.start()
                    resume()
                    process.helper.set(FakeHelperPort.died())
                    val started = process.start()
                    advanceTimeBy(ORPHAN_MS + 1)
                    Triple(label, listOf(refused, started, process.launches > 0), listOf(false, true, true))
                }
            assertRows(rows)
        }

    @Test
    fun `the launch under way is cut off, once it is on record that they are stopped`() =
        runTest {
            val process = Process(this, record)
            var recorded: Boolean? = null
            process.start {
                try {
                    awaitCancellation()
                } finally {
                    recorded = later().launchesStopped
                }
            }
            process.helper.set(FakeHelperPort.died())
            runCurrent()
            assertEquals(1 to null, process.launches to recorded)
            process.stop()
            assertEquals(true, recorded)
        }

    @Test
    fun `whether they are allowed is read under the slot's lock, so no stop comes between that and the start`() {
        val slot = AutoLaunchSlot()
        val locked = mutableListOf<Boolean>()
        val watched = AdbPairingRecord(WatchedPrefs(prefs) { locked += Thread.holdsLock(slot) })
        record.stopLaunches()
        locked.clear()
        assertFalse(startIfAllowed(slot, watched) { throw AssertionError("started though not allowed") })
        assertEquals(setOf(true), locked.toSet())
    }

    @Test
    fun `the record keeps that they are stopped until they go on, a pairing succeeds or the user unpairs`() {
        val fails = PairingResult.Failed(PairingFailure.WRONG_CODE, "test")
        val rows =
            listOf<Triple<String, () -> Unit, Pair<Boolean, Boolean>>>(
                Triple("paired", {}, false to true),
                Triple("stopped", { record.stopLaunches() }, true to false),
                Triple("a pairing that failed", { record.pairingEnded(fails, "other") }, true to false),
                Triple("let go on", { assertTrue(record.resumeLaunches()) }, false to true),
                Triple("let go on twice", { assertFalse(record.resumeLaunches()) }, false to true),
                Triple("stopped, paired again", {
                    record.stopLaunches()
                    pair(record)
                }, false to true),
                Triple("stopped, unpaired", {
                    record.stopLaunches()
                    record.forget()
                }, false to false),
            ).map { (label, change, want) ->
                change()
                Triple(label, later().let { it.launchesStopped to it.launchesAllowed }, want)
            }
        assertRows(rows)
    }

    @Test
    fun `that they are stopped is on the disk as the stop returns`() {
        val watched = WatchedPrefs(prefs)
        AdbPairingRecord(watched).stopLaunches()
        assertEquals(listOf("commit"), watched.writes)
    }

    @Test
    fun `the stop tells whether it reached the disk`() =
        runTest {
            prefs.edit().putInt("flushed", 1).commit()
            val told = mutableListOf<Boolean>()
            val dir = File(app.dataDir, "shared_prefs")
            check(dir.setWritable(false))
            try {
                stopLaunches(AutoLaunchSlot(), record) { told += it }
            } finally {
                check(dir.setWritable(true))
            }
            stopLaunches(AutoLaunchSlot(), record) { told += it }
            assertEquals(listOf(false, true), told)
        }

    @Test
    fun `the app stops and resumes them in its own pairing record`() =
        runTest {
            HelperAutoLaunch.stopLaunches(app) {}
            assertTrue(pairingRecordOf(app).launchesStopped)
            HelperAutoLaunch.resumeLaunches(app)
            assertFalse(pairingRecordOf(app).launchesStopped)
        }

    private companion object {
        const val PREFS = "test_launches_stopped"
        const val ORPHAN_MS = 5_000L
        const val INTERVAL_MS = 10_000L
    }
}
