package dev.phoneagent.app.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.helper.FakeHelper
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.core.adb.AdbCommand
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.IdentityLoad
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingCode
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.privileged.handoff.AppBuild
import dev.phoneagent.privileged.handoff.HandoffBundles
import dev.phoneagent.privileged.handoff.HandoffContract.SHELL_UID
import dev.phoneagent.privileged.handoff.HandoffNonces
import dev.phoneagent.privileged.handoff.HelperOffer
import dev.phoneagent.privileged.handoff.NonceSlots
import dev.phoneagent.privileged.handoff.NonceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File

/** The user unpairs: automatic launches stop, every helper goes, and the pairing and its key are forgotten. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UnpairTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val prefsDir = File(app.dataDir, "shared_prefs")
    private val record = AdbPairingRecord(prefs)
    private val config =
        LaunchConfig(orphanResumeMs = ORPHAN_MS, handoffTimeoutMs = 1_000, minLaunchIntervalMs = INTERVAL_MS)
    private val helper = FakeHelperPort()
    private val reports = MutableStateFlow<LaunchReport?>(null)
    private val rounds = MutableStateFlow(0L)

    /** Start times of the launches, in virtual ms. */
    private val starts = mutableListOf<Long>()

    /** Who is told when wireless debugging changes; closing leaves them, as a change under way does. */
    private val watching = mutableListOf<(Boolean?) -> Unit>()

    private fun TestScope.autoLaunch(launch: suspend () -> LaunchOutcome = { LaunchOutcome.NoHandoff(0) }) =
        HelperAutoLaunch(
            helper,
            {
                starts += testScheduler.currentTime
                launch()
            },
            CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            config,
            reports,
            rounds,
            { changed ->
                watching += changed
                AutoCloseable {}
            },
        ) { testScheduler.currentTime }

    /** Seals nothing. */
    private val wrap =
        object : KeyWrap {
            /** Called as the sealing key is deleted. */
            var forgetting: () -> Unit = {}

            override fun seal(plain: ByteArray): ByteArray = plain

            override fun open(sealed: ByteArray): ByteArray = sealed

            override fun forget() = forgetting()
        }

    private val file: File by lazy { File(folder.root, "adb/adbkey.sealed") }

    /** What pairing with an identity comes to. */
    private var pairAt: suspend () -> PairingResult = { PairingResult.Paired(PairedDevice("adb-guid")) }

    private val adb by lazy {
        BuiltinAdb(
            store = SealedFileKeyStore(lazyOf(file), wrap),
            record = record,
            finder = AdbServiceFinder { _, _ -> emptyList() },
            identityName = "test",
            scan = { loopbackScan(IntRange.EMPTY) },
            wirelessDebugging = { true },
            pairAt = { _, _, _ -> pairAt() },
        )
    }

    private suspend fun pair(): PairingResult = adb.pair(PAIRING_PORT, PairingCode("123456"))

    @Test
    fun `what follows the stop runs once the launch under way has ended`() =
        runTest {
            val slot = AutoLaunchSlot()
            var ended = false
            slot.startOrRequest {
                autoLaunch {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { delay(ENDING_MS) }
                        ended = true
                    }
                }
            }
            helper.set(FakeHelperPort.died())
            runCurrent()
            assertEquals(1, starts.size)
            assertTrue(slot.whileStopped { ended })
            assertEquals(ENDING_MS, testScheduler.currentTime)
        }

    @Test
    fun `once stopped, nothing asks for a launch, nor a callback that was under way`() =
        runTest {
            val slot = AutoLaunchSlot()
            lateinit var auto: HelperAutoLaunch
            slot.startOrRequest { autoLaunch().also { auto = it } }
            val listeners = helper.listeners.toList()
            assertEquals(listOf(1, 1), listOf(listeners.size, watching.size))
            slot.whileStopped { }
            assertEquals(0, helper.listeners.size)
            listeners.forEach { it(FakeHelperPort.died()) }
            watching.forEach { it(true) }
            auto.paired()
            auto.retryNow()
            assertFalse("no instance to retry", slot.retry())
            advanceTimeBy(ORPHAN_MS + 10 * INTERVAL_MS)
            assertEquals(emptyList<Long>(), starts)
        }

    @Test
    fun `a stop takes the last report back and ends the round`() =
        runTest {
            val slot = AutoLaunchSlot()
            slot.startOrRequest { autoLaunch() }
            helper.set(FakeHelperPort.died())
            runCurrent()
            assertEquals(LaunchKind.NO_HANDOFF, reports.value?.kind)
            val before = rounds.value
            slot.whileStopped { }
            assertNull(reports.value)
            assertEquals(before + 1, rounds.value)
        }

    @Test
    fun `nothing starts while stopped, and pairing after it starts and launches again`() =
        runTest {
            val slot = AutoLaunchSlot()
            slot.startOrRequest { autoLaunch() }
            slot.whileStopped { assertFalse(slot.startOrRequest { autoLaunch() }) }
            advanceTimeBy(2 * ORPHAN_MS)
            assertEquals(emptyList<Long>(), starts)
            val paired = testScheduler.currentTime
            assertTrue(slot.startOrRequest { autoLaunch() })
            advanceTimeBy(ORPHAN_MS + 1)
            assertEquals(listOf(paired + ORPHAN_MS), starts)
        }

    @Test
    fun `a block that fails leaves the slot able to start again`() =
        runTest {
            val slot = AutoLaunchSlot()
            val failed =
                try {
                    slot.whileStopped<String> { throw UnsupportedOperationException("test") }
                } catch (expected: UnsupportedOperationException) {
                    expected.message
                }
            assertEquals("test", failed)
            assertTrue(slot.startOrRequest { autoLaunch() })
        }

    /**
     * Unpairing while a launch, past its check of the pairing, is about to connect. The connection
     * comes as the helpers or the pairing are forgotten, whichever is first: a launch still alive
     * then runs its command, whose helper hands off again, and caches its port.
     */
    @Test
    fun `a launch under way when the user unpairs runs no command and leaves nothing on record`() =
        runTest {
            val nonces = MemoryNonces()
            val client = client(nonces)
            val connecting = CompletableDeferred<Unit>()
            val connected = CompletableDeferred<Unit>()
            val session = FakeSession()
            val port =
                object : HelperLauncher.Adb {
                    override val notPaired get() = record.notPaired

                    override fun wirelessDebuggingOn() = true

                    override suspend fun connect(): HelperLauncher.Connection {
                        connecting.complete(Unit)
                        connected.await()
                        return Recording(session, record)
                    }
                }
            assertTrue(pair() is PairingResult.Paired)
            val launcher =
                HelperLauncher(port, HelperAutoLaunch.helperOf(client), AdbCommand("launch"), config.handoffTimeoutMs)
            val slot = AutoLaunchSlot()
            slot.startOrRequest { autoLaunch(launcher::launch) }
            advanceTimeBy(ORPHAN_MS + 1)
            assertTrue(connecting.isCompleted)
            val nonceBefore = client.issueLaunchNonce()
            assertEquals(nonceBefore, nonces.slots.launch)

            val connect = {
                connected.complete(Unit)
                runCurrent()
            }
            val forgettingPairing = record.addListener(connect)
            assertTrue(
                unpair(slot, adb) {
                    connect()
                    client.forgetHelpers()
                },
            )
            forgettingPairing.close()
            advanceTimeBy(10 * INTERVAL_MS)

            assertEquals("commands run", 0, session.runs.size)
            assertEquals(NonceSlots(), nonces.slots)
            assertEquals(HelperState.NotConnected, client.state)
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
            assertNull(record.portCache.load())
            assertFalse(file.exists())
        }

    @Test
    fun `as the pairing is forgotten the helper was told to stop and no nonce is left`() =
        runTest {
            val nonces = MemoryNonces()
            val client = client(nonces)
            val connected = FakeHelper()
            val offer = HelperOffer(SHELL_UID, FakeHelper.PID, true, client.issueLaunchNonce(), "/a", 1)
            client.offer(HandoffBundles.offer(connected, offer), SHELL_UID, FakeHelper.PID)
            assertTrue("${client.state}", client.state is HelperState.Connected)
            client.issueLaunchNonce()
            pair()
            val then = mutableSetOf<Pair<NonceSlots, Boolean>>()
            val watching = record.addListener { then += nonces.slots to ("shutdown" in connected.calls) }
            assertTrue(unpair(AutoLaunchSlot(), adb, client::forgetHelpers))
            watching.close()
            assertEquals(setOf(NonceSlots() to true), then)
        }

    @Test
    fun `a step that fails is told, by its class only, with the rest done, and unpairing again does it`() =
        runTest {
            pair()
            val slot = AutoLaunchSlot()
            slot.startOrRequest { autoLaunch() }
            val failure = IllegalStateException("cannot write /data/a/file")
            val outcome =
                try {
                    unpair(slot, adb) { throw failure }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (escaped: IllegalStateException) {
                    // Only the injected failure may stand for a missing result.
                    if (escaped !== failure) throw escaped
                    null
                }
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
            assertFalse(file.exists())
            assertFalse("no launches", slot.retry())
            assertEquals(false, outcome)
            val logged = ShadowLog.getLogs().filter { "forgotten" in it.msg }.map { it.msg to it.throwable }
            val said = "not every helper was forgotten: java.lang.IllegalStateException" to null
            assertEquals(listOf<Pair<String, Throwable?>>(said), logged)
            var again = 0
            assertTrue(unpair(slot, adb) { again++ })
            assertEquals(1, again)
        }

    private fun client(nonces: NonceStore) =
        HelperClient(HandoffNonces(nonces, { 1_000L }, { 7 }), { AppBuild(versionCode = 1, apkPath = "/a") }) {}

    @Test
    fun `a forgotten identity is not used again, and the next pairing makes and records a new one`() =
        runTest {
            pair()
            val paired = adb.identity()?.identity?.fingerprint
            assertTrue(adb.forget())
            assertFalse(file.exists())
            assertEquals(NotPairedReason.USER_UNPAIRED, adb.notPaired)
            val next = adb.identity()
            assertEquals(IdentityLoad.Origin.CREATED, next?.origin)
            assertNotEquals(paired, next?.identity?.fingerprint)
            assertEquals(NotPairedReason.USER_UNPAIRED, adb.notPaired)
            pair()
            assertNull(adb.notPaired)
            assertEquals(next?.identity?.fingerprint, adb.identity()?.identity?.fingerprint)
        }

    @Test
    fun `the record is forgotten before the key is deleted, so a process that dies between launches nothing`() =
        runTest {
            pair()
            val then = mutableListOf<NotPairedReason?>()
            wrap.forgetting = { then += record.notPaired }
            assertTrue(adb.forget())
            assertEquals(listOf<NotPairedReason?>(NotPairedReason.USER_UNPAIRED), then)
        }

    @Test
    fun `the record is on the disk as it is forgotten, before the key is deleted`() {
        val watched = WatchedPrefs(prefs)
        assertTrue(AdbPairingRecord(watched).forget())
        assertEquals(listOf("commit"), watched.writes)
    }

    @Test
    fun `a record the disk does not take is told, forgotten in this process, with the key deleted`() =
        runTest {
            pair()
            prefs.edit().putInt("flushed", 1).commit()
            check(prefsDir.setWritable(false))
            val forgotten =
                try {
                    adb.forget()
                } finally {
                    check(prefsDir.setWritable(true))
                }
            assertFalse("said to be done", forgotten)
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
            assertFalse("the key", file.exists())
            assertTrue("the next process", nextProcess("not_saved").isPaired)
            assertTrue("tried again", adb.forget())
            assertEquals(NotPairedReason.USER_UNPAIRED, nextProcess("saved").notPaired)
        }

    /** The record as a process that starts now reads it; [copy] names it, as a file is read once. */
    private fun nextProcess(copy: String): AdbPairingRecord {
        File(prefsDir, "$PREFS.xml").copyTo(File(prefsDir, "$copy.xml"))
        return AdbPairingRecord(app.getSharedPreferences(copy, Context.MODE_PRIVATE))
    }

    /** The identity is loaded first, as each load is on another thread: the rest is on the test's. */
    @Test
    fun `forgetting waits for the pairing under way, which a launch reading the identity does not`() =
        runTest {
            val answer = CompletableDeferred<PairingResult>()
            adb.identity()
            pairAt = { answer.await() }
            val pairing = backgroundScope.async { pair() }
            runCurrent()
            val forgetting = backgroundScope.async { adb.forget() }
            val reading = backgroundScope.async { adb.identity() }
            runCurrent()
            assertTrue("the identity is read while the pairing waits", reading.isCompleted)
            assertFalse("forgotten while the pairing was under way", forgetting.isCompleted)
            answer.complete(PairingResult.Paired(PairedDevice("adb-guid")))
            runCurrent()
            assertTrue(pairing.isCompleted)
            assertTrue(forgetting.isCompleted)
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
            assertFalse(file.exists())
        }

    @Test
    fun `a pairing that ends as the user unpairs starts no launches`() =
        runTest {
            val answer = CompletableDeferred<PairingResult>()
            adb.identity()
            pairAt = { answer.await() }
            val slot = AutoLaunchSlot()
            var started: Boolean? = null
            backgroundScope.launch {
                pair()
                started = slot.startOrRequest { autoLaunch() }
            }
            runCurrent()
            val unpairing = backgroundScope.async { unpair(slot, adb) {} }
            runCurrent()
            answer.complete(PairingResult.Paired(PairedDevice("adb-guid")))
            runCurrent()
            assertTrue(unpairing.isCompleted)
            assertEquals(false, started)
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
        }

    @Test
    fun `a key file that stays is said, by the failure's class only, with the pairing forgotten all the same`() =
        runTest {
            pair()
            file.delete()
            file.mkdirs()
            File(file, "in the way").writeText("not ours")
            assertFalse(adb.forget())
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
            val logged = ShadowLog.getLogs().filter { "cannot delete" in it.msg }.map { it.msg to it.throwable }
            assertEquals(listOf("cannot delete the stored adb identity: java.io.IOException" to null), logged)
        }

    private class MemoryNonces : NonceStore {
        var slots = NonceSlots()

        override fun load(): NonceSlots = slots

        override fun save(slots: NonceSlots) {
            this.slots = slots
        }
    }

    /** [session], whose end [record] is told, as BuiltinAdb's sessions do. */
    private class Recording(
        private val session: FakeSession,
        private val record: AdbPairingRecord,
    ) : HelperLauncher.Connection.Open by session {
        override fun ended(outcome: LaunchOutcome) = record.connectionEnded(ADBD_PORT, outcome)
    }
}

private const val PREFS = "test_unpair"
private const val ORPHAN_MS = 5_000L
private const val INTERVAL_MS = 10_000L
private const val ENDING_MS = 300L
private const val PAIRING_PORT = 12_345
private const val ADBD_PORT = 37_133
