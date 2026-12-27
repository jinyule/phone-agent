package dev.phoneagent.app.model.chatgpt

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.MAX_SESSION_RECORD_BYTES
import dev.phoneagent.core.model.chatgpt.VaultLost
import dev.phoneagent.core.model.chatgpt.VaultUnavailable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class FileVaultTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val pool = Executors.newSingleThreadExecutor { work -> Thread(work, IO_THREAD) }
    private val io = pool.asCoroutineDispatcher()
    private val cipher = SoftwareCipher()
    private val dir by lazy { File(temp.root, "chatgpt") }
    private val files by lazy { ChatGptVaultFiles(dir, cipher) }
    private val vault by lazy { FileVault(files, io) }
    private val ref = SecretRef("chatgpt-1")
    private val other = SecretRef("chatgpt-2")

    @After
    fun stopThread() {
        pool.shutdown()
    }

    private fun record(text: String = RECORD): ByteArray = text.toByteArray(Charsets.UTF_8)

    @Test
    fun recordsAreKeptEachUnderItsRefUntilDeleted() =
        runBlocking {
            assertNull(vault.read(ref))
            vault.write(ref, record())
            vault.write(other, record("another record"))
            assertArrayEquals(record(), vault.read(ref))
            assertArrayEquals(record("another record"), vault.read(other))

            vault.delete(ref)

            assertNull(vault.read(ref))
            assertArrayEquals(record("another record"), vault.read(other))
            vault.delete(ref)
        }

    @Test
    fun theLargestRecordTheSignInCodeMakesIsKept() =
        runBlocking {
            val largest = ByteArray(MAX_SESSION_RECORD_BYTES) { it.toByte() }
            val given = largest.copyOf()
            vault.write(ref, given)
            assertArrayEquals(largest, vault.read(ref))
            assertArrayEquals("no copy of the tokens is left behind", ByteArray(largest.size), given)
        }

    @Test
    fun aKeystoreFailingForNowIsUnavailableAndTheRecordIsReadLater() {
        runBlocking { vault.write(ref, record()) }
        cipher.openFailure = KeyStoreException("detail")

        val failed = assertThrows(IOException::class.java) { runBlocking { vault.read(ref) } }

        assertEquals(VaultUnavailable::class.java, failed.javaClass)
        assertTrue(failed.message, ref.value in failed.message!! && "KeyStoreException" in failed.message!!)
        assertTrue(failed.message, "detail" !in failed.message!!)
        cipher.openFailure = null
        assertArrayEquals(record(), runBlocking { vault.read(ref) })
    }

    @Test
    fun aRecordWhoseKeyIsGoneIsLost() {
        runBlocking { vault.write(ref, record()) }
        cipher.lose()

        val failed = assertThrows(IOException::class.java) { runBlocking { vault.read(ref) } }

        assertEquals(VaultLost::class.java, failed.javaClass)
        assertTrue(failed.message, ref.value in failed.message!!)
    }

    @Test
    fun aRecordNotWrittenAndOneNotDeletedAreFailures() {
        runBlocking { vault.write(ref, record()) }
        cipher.refuseSeal = true
        assertThrows(IOException::class.java) { runBlocking { vault.write(ref, record("newer")) } }
        assertArrayEquals(record(), runBlocking { vault.read(ref) })

        // Not deletable: a directory that holds something, in the record's place.
        val file = dir.listFiles()!!.single()
        assertTrue(file.delete() && File(file, "held").mkdirs())
        assertThrows(IOException::class.java) { runBlocking { vault.delete(ref) } }
    }

    /** Settings are text from a file: they can name a ref that no record was ever kept under. */
    @Test
    fun aRefNoRecordCanHaveHasNoneAndTakesNone() {
        for (bad in listOf(SecretRef("r".repeat(101)), SecretRef("chatgpt-" + '\uD800'))) {
            val record = record()
            assertEquals(
                listOf("null", "kotlin.Unit", IOException::class.java.name),
                listOf(
                    outcome { vault.read(bad) },
                    outcome { vault.delete(bad) },
                    outcome { vault.write(bad, record) },
                ),
            )
            assertArrayEquals("consumed like any other", ByteArray(RECORD.length), record)
            assertFalse(dir.exists())
        }
    }

    /** What [call] gives, or the class of what it throws. */
    private fun outcome(call: suspend () -> Any?): String =
        runCatching { runBlocking { call() } }.fold({ "$it" }, { it.javaClass.name })

    @Test
    fun everyCallReachesTheFilesOnTheIoThread() =
        runBlocking {
            val threads = mutableListOf<String>()

            fun watched() =
                FileVault(
                    ChatGptVaultFiles(
                        lazy {
                            threads += Thread.currentThread().name.substringBefore(" @")
                            dir
                        },
                        cipher,
                    ),
                    io,
                )
            watched().write(ref, record())
            watched().read(ref)
            watched().delete(ref)
            assertEquals(List(3) { IO_THREAD }, threads)
        }

    private companion object {
        const val IO_THREAD = "vault-io"
        const val RECORD = "a sign-in record"
    }
}
