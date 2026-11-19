package dev.phoneagent.app.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.setup.assertRows
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingFailure
import dev.phoneagent.core.adb.PairingResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.net.ServerSocket

/** [BuiltinAdb.pair] for the setup: the app's own outcome, and nothing of the code in the log. */
@RunWith(RobolectricTestRunner::class)
class BuiltinAdbPairTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val prefs =
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(
            "test_builtin_adb_pair",
            Context.MODE_PRIVATE,
        )

    /** Seals nothing; [seal] throws [sealFailure] when one is set. */
    private class PlainWrap : KeyWrap {
        var sealFailure: IOException? = null

        override fun seal(plain: ByteArray): ByteArray {
            sealFailure?.let { throw it }
            return plain
        }

        override fun open(sealed: ByteArray): ByteArray = sealed
    }

    private val wrap = PlainWrap()
    private val file: File by lazy { File(folder.root, "adb/adbkey.sealed") }

    private fun adb(): BuiltinAdb =
        BuiltinAdb(
            store = SealedFileKeyStore(file, wrap),
            record = AdbPairingRecord(prefs),
            finder = AdbServiceFinder { _, _ -> emptyList() },
            identityName = "test",
            scan = { loopbackScan(IntRange.EMPTY) },
            wirelessDebugging = { true },
        )

    @Test
    fun `every pairing result is an outcome of its own`() {
        val failed =
            PairingFailure.entries.map { failure ->
                Triple(failure.name, outcomeOf(PairingResult.Failed(failure, "detail")).name, failure.name)
            }
        val paired = outcomeOf(PairingResult.Paired(PairedDevice("guid"))).name
        assertRows(failed + Triple("paired", paired, PairingOutcome.PAIRED.name))
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a port nothing answers is unreachable, and nothing is paired`() =
        runBlocking {
            val adb = adb()
            assertEquals(PairingOutcome.UNREACHABLE, adb.pair(closedPort(), CODE))
            assertFalse(adb.isPaired)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `an identity that cannot be stored fails the pairing, logged by its classes only`() =
        runBlocking {
            wrap.sealFailure = IOException("keystore says $SECRET_DETAIL")
            val adb = adb()
            assertEquals(PairingOutcome.KEY_STORE_FAILED, adb.pair(closedPort(), CODE))
            assertFalse(adb.isPaired)
            val logged = ShadowLog.getLogs().single { "cannot store the adb identity" in it.msg }
            assertTrue(logged.msg, logged.msg.endsWith(": java.io.IOException"))
            assertNull(logged.throwable)
            assertTrue(ShadowLog.getLogs().none { SECRET_DETAIL in it.msg })
        }

    @Test(timeout = TIMEOUT_MS)
    fun `no pairing puts the code in the log`() =
        runBlocking {
            val adb = adb()
            adb.pair(closedPort(), CODE)
            wrap.sealFailure = IOException("unavailable")
            folder.root.resolve("adb").deleteRecursively()
            adb().pair(closedPort(), CODE)
            val leaks = ShadowLog.getLogs().filter { CODE in it.msg || CODE in it.throwable?.toString().orEmpty() }
            assertEquals(emptyList<ShadowLog.LogItem>(), leaks)
            assertTrue(ShadowLog.getLogs().any { "pairing: UNREACHABLE" in it.msg })
        }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val CODE = "482913"
        const val SECRET_DETAIL = "alias-7"

        /** A loopback port nothing listens on any more. */
        fun closedPort(): Int = ServerSocket(0).use { it.localPort }
    }
}
