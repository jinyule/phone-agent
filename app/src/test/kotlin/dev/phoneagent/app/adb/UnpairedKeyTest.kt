package dev.phoneagent.app.adb

import android.app.Application
import android.content.Context
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.setup.assertRows
import dev.phoneagent.core.adb.AdbServiceFinder
import dev.phoneagent.core.adb.IdentityLoad
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingCode
import dev.phoneagent.core.adb.PairingFailure
import dev.phoneagent.core.adb.PairingResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

/**
 * A key still stored though the user unpaired: deleting it failed, or the process died before it.
 * Nothing uses it again, it is deleted later, and until then it is said, in later processes too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UnpairedKeyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val record = AdbPairingRecord(app.getSharedPreferences("test_unpaired_key", Context.MODE_PRIVATE))
    private val file: File by lazy { File(folder.root, "adb/adbkey.sealed") }
    private val paired = PairingResult.Paired(PairedDevice("adb-guid"))
    private var pairAt: suspend () -> PairingResult = { paired }

    /** The identities paired with, in order. */
    private val pairedWith = mutableListOf<String>()

    /** Seals nothing. */
    private object NoWrap : KeyWrap {
        override fun seal(plain: ByteArray): ByteArray = plain

        override fun open(sealed: ByteArray): ByteArray = sealed

        override fun forget() = Unit
    }

    /** A key file that stays when it is deleted. */
    private class Undeletable(
        file: File,
    ) : AtomicFile(file) {
        override fun delete() = Unit
    }

    /** A client as a process that starts makes it, on the same files; [stays]: the key cannot be deleted. */
    private fun process(stays: Boolean = false): BuiltinAdb =
        BuiltinAdb(
            store = SealedFileKeyStore(lazyOf(file), NoWrap) { if (stays) Undeletable(it) else AtomicFile(it) },
            record = record,
            finder = AdbServiceFinder { _, _ -> emptyList() },
            identityName = "test",
            scan = { loopbackScan(IntRange.EMPTY) },
            wirelessDebugging = { true },
            pairAt = { identity, _, _ ->
                pairedWith += identity.fingerprint
                pairAt()
            },
        )

    private suspend fun BuiltinAdb.pair() = pair(PORT, PairingCode(CODE))

    /** An identity that paired, still stored after the user unpaired; its fingerprint. */
    private suspend fun leftKey(): String {
        process().pair()
        record.forget()
        assertTrue(file.exists())
        return pairedWith.single()
    }

    /** The files next to the key file. */
    private fun files(): List<String> =
        file.parentFile!!
            .list()
            .orEmpty()
            .sorted()

    @Test
    fun `pairing again deletes the key left and pairs a new one`() =
        runTest {
            val old = leftKey()
            val next = process()
            assertTrue(next.keyLeft.value)
            next.pair()
            assertEquals(2, pairedWith.size)
            assertNotEquals(old, pairedWith.last())
            assertEquals(listOf(file.name), files())
            assertNull(next.notPaired)
            assertFalse(next.keyLeft.value)
            assertEquals("the next process", pairedWith.last(), process().identity()?.identity?.fingerprint)
        }

    @Test
    fun `pairing again with a key left that cannot be deleted sets it aside and pairs a new one`() =
        runTest {
            val old = leftKey()
            val before = file.readBytes()
            val next = process(stays = true)
            pairAt = { PairingResult.Failed(PairingFailure.WRONG_CODE, "test") }
            next.pair()
            assertNotEquals(old, pairedWith.last())
            val aside = File(file.parentFile, files().single { it != file.name })
            assertTrue("the old key is out of the way", before.contentEquals(aside.readBytes()))
            assertTrue("some of it is left", next.keyLeft.value)
            next.pair()
            assertEquals("the new one is kept", pairedWith[1], pairedWith[2])
        }

    @Test
    fun `a key left that can be neither deleted nor moved fails the pairing, which tries nothing with it`() =
        runTest {
            leftKey()
            val dir = file.parentFile!!
            check(dir.setWritable(false))
            val outcome =
                try {
                    process().pair(PORT, CODE)
                } finally {
                    dir.setWritable(true)
                }
            assertEquals(PairingOutcome.KEY_STORE_FAILED, outcome)
            assertEquals("paired with", 1, pairedWith.size)
            assertEquals(NotPairedReason.USER_UNPAIRED, record.notPaired)
        }

    @Test
    fun `reading the identity does not load the key left`() =
        runTest {
            val old = leftKey()
            val load = process().identity()
            assertEquals(IdentityLoad.Origin.CREATED, load?.origin)
            assertNotEquals(old, load?.identity?.fingerprint)
        }

    @Test
    fun `a process that starts deletes the key left, and only once the user unpaired`() =
        runTest {
            val rows =
                listOf<Triple<String, () -> Unit, Boolean>>(
                    Triple("unpaired", { record.forget() }, false),
                    Triple("paired", { record.pairingEnded(paired, pairedWith.last()) }, true),
                    Triple("replaced", {
                        record.pairingEnded(paired, "another")
                        record.identityLoaded(IdentityLoad.Origin.STORED, pairedWith.last())
                    }, true),
                ).map { (label, change, stays) ->
                    process().pair()
                    change()
                    val next = process()
                    next.deleteKeyLeft()
                    Triple(label, file.exists() to next.keyLeft.value, stays to false)
                }
            assertRows(rows)
        }

    /** Without this app's own start, which does the same in the background. */
    @Test
    @Config(application = Application::class)
    fun `the app deletes the key left as its process starts`() {
        ReflectionHelpers.setStaticField(BuiltinAdb::class.java, "instance", null)
        val sealed = File(app.noBackupFilesDir, "adb/adbkey.sealed")
        sealed.parentFile!!.mkdirs()
        sealed.writeBytes(byteArrayOf(1, 2, 3))
        pairingRecordOf(app).forget()
        assertTrue("said before", keyLeftOf(app).value)
        HelperAutoLaunch.startIfPaired(app)
        assertFalse(sealed.exists())
        assertFalse("said after", keyLeftOf(app).value)
    }

    @Test
    fun `a key made since the user unpaired is not deleted as one left, nor said to be one`() =
        runTest {
            leftKey()
            val next = process()
            pairAt = { PairingResult.Failed(PairingFailure.WRONG_CODE, "test") }
            next.pair()
            next.deleteKeyLeft()
            assertTrue(file.exists())
            assertFalse(next.keyLeft.value)
            pairAt = { paired }
            next.pair()
            assertEquals(pairedWith[1], pairedWith[2])
            assertNull(next.notPaired)
        }

    @Test
    fun `while a pairing is under way deleting the key left returns at once and leaves the pairing its key`() =
        runTest {
            leftKey()
            val next = process()
            val answer = CompletableDeferred<PairingResult>()
            next.identity()
            pairAt = { answer.await() }
            val pairing = backgroundScope.async { next.pair() }
            runCurrent()
            next.deleteKeyLeft()
            assertTrue(file.exists())
            answer.complete(paired)
            runCurrent()
            assertTrue(pairing.isCompleted)
            assertNull(next.notPaired)
        }

    @Test
    fun `that some of the key is left is said until it is deleted, across processes`() =
        runTest {
            process().pair()
            val undeletable = process(stays = true)
            assertFalse("before", undeletable.keyLeft.value)
            assertFalse("deleted", undeletable.forget())
            val said = mutableListOf(undeletable.keyLeft.value)
            val next = process(stays = true)
            said += next.keyLeft.value
            next.deleteKeyLeft()
            said += next.keyLeft.value
            val last = process()
            said += last.keyLeft.value
            last.deleteKeyLeft()
            said += last.keyLeft.value
            said += process().keyLeft.value
            assertEquals(listOf(true, true, true, true, false, false), said)
        }

    private companion object {
        const val PORT = 12_345
        const val CODE = "123456"
    }
}
