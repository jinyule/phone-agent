package dev.phoneagent.app.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.core.adb.AdbEndpoint
import dev.phoneagent.core.adb.AdbIdentity
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.IdentityLoad
import dev.phoneagent.core.adb.LocalPortScan
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingCode
import dev.phoneagent.core.adb.PairingFailure
import dev.phoneagent.core.adb.PairingResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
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
import java.security.UnrecoverableKeyException

/**
 * [BuiltinAdb.identity] over a real [SealedFileKeyStore] and pairing record; AtomicFile and
 * SharedPreferences: Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
class BuiltinAdbIdentityTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val prefs =
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(
            "test_builtin_adb_identity",
            Context.MODE_PRIVATE,
        )

    /** Seals nothing; [open] counts in [opens], and throws [openFailure] when one is set. */
    private class PlainWrap : KeyWrap {
        var openFailure: Exception? = null
        var opens = 0

        override fun seal(plain: ByteArray): ByteArray = plain

        override fun open(sealed: ByteArray): ByteArray {
            opens++
            openFailure?.let { throw it }
            return sealed
        }

        override fun forget() = Unit
    }

    private val pairingFailure = PairingResult.Failed(PairingFailure.UNREACHABLE, "test endpoint")
    private var triedPairingWith: AdbIdentity? = null
    private val wrap = PlainWrap()
    private val file: File by lazy { File(folder.root, "adb/adbkey.sealed") }
    private val store by lazy { SealedFileKeyStore(lazyOf(file), wrap) }

    /** How often a search asked mDNS or made the loopback scan. */
    private var searched = 0

    /** A client as a new process makes it, on the same files. */
    private fun adb(): BuiltinAdb =
        BuiltinAdb(
            store = store,
            record = AdbPairingRecord(prefs),
            finder =
                AdbServiceFinder { _, _ ->
                    searched++
                    emptyList()
                },
            identityName = NAME,
            // No hosts: a scan that probes nothing, so a search that should not run fails an assertion.
            scan = {
                searched++
                LocalPortScan(hosts = { emptyList() })
            },
            wirelessDebugging = { true },
            pairAt = { identity, endpoint, code ->
                assertEquals(AdbEndpoint(host = "127.0.0.1", port = TEST_PORT), endpoint)
                assertEquals(CODE, code)
                triedPairingWith = identity
                pairingFailure
            },
        )

    @Test(timeout = TIMEOUT_MS)
    fun `a process that died between replacing the identity and the record still reports the replacement`() =
        runBlocking {
            val paired = AdbIdentity.loadOrCreate(store, NAME).identity
            AdbPairingRecord(prefs).pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), paired.fingerprint)
            // An unknown format: the next load replaces the identity, and the process dies before
            // BuiltinAdb.identity tells the record.
            file.writeBytes(byteArrayOf(2))
            assertEquals(IdentityLoad.Origin.REPLACED, AdbIdentity.loadOrCreate(store, NAME).origin)
            val next = adb()
            assertEquals(IdentityLoad.Origin.STORED, next.identity()?.origin)
            assertEquals(NotPairedReason.IDENTITY_REPLACED, next.notPaired)
            assertFalse(next.isPaired)
        }

    /** The files next to the key file set aside. */
    private fun asides(): List<File> = file.parentFile!!.listFiles()!!.filter { ".unreadable-" in it.name }

    /** An identity that paired, sealed in [file], which from now on cannot be opened. */
    private suspend fun pairedThenUnreadable(): ByteArray {
        pairedThen(UnrecoverableKeyException("persistent invalid key blob"))
        return file.readBytes()
    }

    /** An identity that paired, sealed in [file], whose opening fails with [failure] from now on. */
    private suspend fun pairedThen(failure: Exception): AdbIdentity {
        val paired = AdbIdentity.loadOrCreate(store, NAME).identity
        AdbPairingRecord(prefs).pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), paired.fingerprint)
        wrap.openFailure = failure
        return paired
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a launch while the sealing key is gone leaves the identity, the record and adbd alone, each time`() =
        runBlocking {
            pairedThen(WrapKeyLost("the keystore holds no key"))
            val before = file.readBytes()
            val adb = adb()
            val connections = List(2) { adb.connect() }
            assertEquals(List(2) { HelperLauncher.Connection.IdentityUnusable }, connections)
            assertEquals("read each time", 2, wrap.opens)
            assertArrayEquals(before, file.readBytes())
            assertTrue(asides().isEmpty())
            assertTrue(adb.isPaired)
            assertFalse(adb.lastRefused)
            assertEquals("searched", 0, searched)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `once the sealing key opens again, a launch uses the identity that paired, and sets nothing aside`() =
        runBlocking {
            val paired = pairedThen(WrapKeyLost("the keystore holds no key"))
            val before = file.readBytes()
            val adb = adb()
            assertEquals(HelperLauncher.Connection.IdentityUnusable, adb.connect())
            wrap.openFailure = null
            val load = adb.identity()
            assertEquals(IdentityLoad.Origin.STORED, load?.origin)
            assertEquals(paired.fingerprint, load?.identity?.fingerprint)
            assertArrayEquals(before, file.readBytes())
            assertTrue(asides().isEmpty())
            assertTrue(adb.isPaired)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pairing while the sealing key is gone sets the identity aside and pairs a new one`() =
        runBlocking {
            pairedThen(WrapKeyLost("the keystore holds no key"))
            val before = file.readBytes()
            val adb = adb()
            assertEquals(HelperLauncher.Connection.IdentityUnusable, adb.connect())
            assertEquals(pairingFailure, adb.pair(TEST_PORT, CODE))
            assertEquals(adb.identity()?.identity?.fingerprint, triedPairingWith?.fingerprint)
            assertEquals("set aside", listOf(before.toList()), asides().map { it.readBytes().toList() })
            assertFalse(before.contentEquals(file.readBytes()))
            assertEquals(NotPairedReason.IDENTITY_REPLACED, adb.notPaired)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pairing while the identity cannot be read sets it aside and pairs a new one`() =
        runBlocking {
            val before = pairedThenUnreadable()
            val adb = adb()
            assertEquals(pairingFailure, adb.pair(TEST_PORT, CODE))
            assertEquals(adb.identity()?.identity?.fingerprint, triedPairingWith?.fingerprint)
            assertArrayEquals(before, asides().single().readBytes())
            assertFalse(before.contentEquals(file.readBytes()))
            assertEquals(NotPairedReason.IDENTITY_REPLACED, adb.notPaired)
            val logged = ShadowLog.getLogs().filter { "cannot read the adb identity" in it.msg }
            assertEquals(
                "cannot read the adb identity (java.io.IOException < java.security.UnrecoverableKeyException); " +
                    "pairing sets it aside for a new one",
                logged.single().msg,
            )
            assertNull(logged.single().throwable)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a launch while the identity cannot be read fails and keeps it`() =
        runBlocking {
            val before = pairedThenUnreadable()
            val adb = adb()
            repeat(2) { attempt ->
                val failure =
                    try {
                        adb.connect()
                        null
                    } catch (expected: IOException) {
                        expected
                    }
                val causes = generateSequence(failure?.cause) { cause -> cause.cause }
                assertTrue("$attempt: $failure", causes.any { cause -> cause is UnrecoverableKeyException })
            }
            assertArrayEquals(before, file.readBytes())
            assertTrue(asides().isEmpty())
            assertTrue(adb.isPaired)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a launch while the identity file cannot be opened fails and keeps it, each time`() =
        runBlocking {
            // A launch that fails to read the identity file must leave the file in place.
            val paired = AdbIdentity.loadOrCreate(store, NAME).identity
            AdbPairingRecord(prefs).pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), paired.fingerprint)
            val before = file.readBytes()
            assertTrue(file.setReadable(false))
            val adb = adb()
            val failures =
                try {
                    List(2) {
                        try {
                            adb.connect()
                            null
                        } catch (expected: IOException) {
                            // A launch of an identity that cannot be read now, as the launch report counts it.
                            expected
                        }
                    }
                } finally {
                    file.setReadable(true)
                }
            assertTrue("$failures", failures.all { it != null })
            assertArrayEquals(before, file.readBytes())
            assertTrue(asides().isEmpty())
            assertTrue(adb.isPaired)
            assertEquals(paired.fingerprint, adb.identity()?.identity?.fingerprint)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `only the latest key set aside is kept`() {
        store.write(byteArrayOf(1, 2, 3))
        store.setAside()
        assertNull(store.read())
        store.setAside()
        store.write(byteArrayOf(4, 5, 6))
        val latest = file.readBytes()
        store.setAside()
        assertArrayEquals(latest, asides().single().readBytes())
        assertNull(store.read())
    }

    private companion object {
        const val NAME = "test"
        const val TIMEOUT_MS = 30_000L

        const val TEST_PORT = 12345
        val CODE = PairingCode("123456")
    }
}
