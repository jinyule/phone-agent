package dev.phoneagent.app.setup

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.BuiltinAdb
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.KeyWrap
import dev.phoneagent.app.adb.NotPairedReason
import dev.phoneagent.app.adb.SealedFileKeyStore
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import dev.phoneagent.app.adb.loopbackScan
import dev.phoneagent.app.adb.pairingRecordOf
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.ui.setup.SetupViewModel
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.security.GeneralSecurityException

/**
 * The process's own objects, wired as the app wires them: what the page's buttons reach, and what
 * the page reads. Without the app's own start, which starts the launches in the background; no
 * launch reaches adbd, as wireless debugging is off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SetupWiringTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val record = pairingRecordOf(app)
    private val sealed: File by lazy { File(folder.root, "adbkey.sealed") }
    private val wrap = Wrap()

    /** Seals nothing; while [stuck], the key that seals cannot be deleted. */
    private class Wrap : KeyWrap {
        @Volatile
        var stuck = false

        override fun seal(plain: ByteArray): ByteArray = plain

        override fun open(sealed: ByteArray): ByteArray = sealed

        override fun forget() {
            if (stuck) throw GeneralSecurityException("stuck")
        }
    }

    @Before
    fun freshProcess() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        Settings.Global.putInt(app.contentResolver, WirelessDebuggingSetting.NAME, 0)
        forgetInstances()
        val adb =
            BuiltinAdb(
                store = SealedFileKeyStore(lazyOf(sealed), wrap),
                record = record,
                finder = AdbServiceFinder { _, _ -> emptyList() },
                identityName = "test",
                scan = { loopbackScan(IntRange.EMPTY) },
                wirelessDebugging = { false },
                pairAt = { _, _, _ -> PAIRED },
            )
        ReflectionHelpers.setStaticField(BuiltinAdb::class.java, "instance", adb)
        record.pairingEnded(PAIRED, "fingerprint")
    }

    @After
    fun over() {
        inTime { HelperAutoLaunch.stopLaunches(app) {} }
        forgetInstances()
    }

    private fun forgetInstances() {
        for (one in listOf(SetupCoordinator::class.java, HelperClient::class.java, BuiltinAdb::class.java)) {
            ReflectionHelpers.setStaticField(one, "instance", null)
        }
    }

    private fun <T> inTime(block: suspend () -> T): T = runBlocking { withTimeout(WITHIN_MS) { block() } }

    /** Whether the process launches the helper by itself now. */
    private fun launching(): Boolean {
        val slot = ReflectionHelpers.getStaticField<Any>(HelperAutoLaunch::class.java, "slot")
        return ReflectionHelpers.getField<Any?>(slot, "started") != null
    }

    private fun factsRead(): SetupFacts = AndroidFacts.of(app, SetupConfig()).read()

    /** The page's view model, as its activity makes it. */
    private fun viewModel(store: ViewModelStore): SetupViewModel {
        val extras = MutableCreationExtras()
        extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] = app
        return ViewModelProvider.create(store, SetupViewModel.Factory, extras)[SetupViewModel::class]
    }

    /** The unpairing asked for by [ask] is over; where it stands then. */
    private fun unpaired(ask: () -> Unit): UnpairStage? {
        ask()
        val unpairing = SetupCoordinator.of(app).unpairing
        return inTime { unpairing.state.first { it != UnpairStage.UNPAIRING } }
    }

    @Test
    fun `withdrawing stops the launches on record and in this process, and agreeing starts them again`() {
        HelperAutoLaunch.startIfPaired(app)
        assertTrue("before", launching())
        val auto = SetupCoordinator.of(app).autoSetup
        inTime { auto.withdraw().join() }
        assertEquals("withdrawn", true to false, record.launchesStopped to launching())
        inTime { auto.agree().join() }
        assertEquals("agreed", false to true, record.launchesStopped to launching())
    }

    @Test
    fun `unpairing forgets the helper's nonces, the pairing, its key and the launches`() {
        inTime { BuiltinAdb.of(app).identity() }
        // Not the identity recorded as paired, which drops the pairing: it pairs now.
        record.pairingEnded(PAIRED, "fingerprint")
        HelperAutoLaunch.startIfPaired(app)
        HelperClient.of(app).issueLaunchNonce()
        val nonces = app.getSharedPreferences("helper_handoff", Context.MODE_PRIVATE)
        assertNotNull("a nonce to forget", nonces.getString("launch", null))
        assertTrue("a key to forget", sealed.exists())
        assertNull(unpaired { SetupCoordinator.of(app).unpairing.start() })
        assertNull("the nonce", nonces.getString("launch", null))
        assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
        assertFalse("the key", sealed.exists())
        assertFalse("the launches", launching())
    }

    @Test
    fun `the page's buttons to unpair and to stop reach the process's own`() {
        val store = ViewModelStore()
        try {
            val page = viewModel(store)
            assertTrue(page.handled(SetupAction.STOP_AUTO_SETUP))
            inTime { while (!record.launchesStopped) delay(POLL_MS) }
            unpaired { assertTrue(page.handled(SetupAction.UNPAIR)) }
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `the page reads how the unpairing ended, and a pairing since makes that no longer matter`() {
        wrap.stuck = true
        val ended = unpaired { SetupCoordinator.of(app).unpairing.start() }
        assertEquals(UnpairStage.FAILED, ended)
        assertEquals(UnpairStage.FAILED, factsRead().unpairing)
        SetupCoordinator.of(app).pairing.submit(PairingDigits("123456"), port = 40_000)
        val unpairing = SetupCoordinator.of(app).unpairing.state
        inTime { unpairing.first { it == null } }
        assertNull(factsRead().unpairing)
        assertNull("paired", record.notPaired)
    }

    @Test
    fun `the page reads that some of the key is left, in a process that starts too`() {
        sealed.writeBytes(byteArrayOf(1))
        record.forget()
        val scope = CoroutineScope(Job())
        try {
            val monitor = SetupMonitor.of(app, scope)
            val state = inTime { monitor.state.first { it != null } }
            assertEquals(true, state?.facts?.keyLeft)
            val said =
                state
                    ?.view
                    ?.steps
                    ?.firstOrNull { it.step == SetupStep.PAIRING }
                    ?.issue
            assertEquals(SetupIssue.USER_UNPAIRED_KEY_LEFT, said)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the process starts launches once paired, unless the user stopped them, until resumed`() {
        assertTrue(record.stopLaunches())
        HelperAutoLaunch.startIfPaired(app)
        assertFalse("stopped", launching())
        HelperAutoLaunch.resumeLaunches(app)
        assertTrue("resumed", launching())
    }

    private companion object {
        val PAIRED = PairingResult.Paired(PairedDevice("adb-guid"))
        const val WITHIN_MS = 20_000L
        const val POLL_MS = 10L
    }
}
