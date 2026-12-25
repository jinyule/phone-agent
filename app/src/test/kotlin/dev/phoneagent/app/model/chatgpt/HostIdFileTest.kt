package dev.phoneagent.app.model.chatgpt

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class HostIdFileTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val pool = Executors.newSingleThreadExecutor { work -> Thread(work, IO_THREAD) }
    private val io = pool.asCoroutineDispatcher()
    private val noBackup by lazy { File(temp.root, "no_backup") }
    private val saved by lazy { File(noBackup, "chatgpt-host-id") }

    // One of its own each time, as after a restart of the app.
    private fun hostId() = HostIdFile(lazyOf(noBackup), io)

    @After
    fun stopThread() {
        pool.shutdown()
    }

    @Test
    fun nothingIsSavedAtFirstAndReadingSavesNothing() =
        runBlocking {
            assertNull("no directory", hostId().read())
            assertFalse(noBackup.exists())
            assertTrue(noBackup.mkdirs())
            assertNull("an empty directory", hostId().read())
            assertEquals(emptyList<String>(), noBackup.list()!!.toList())
        }

    @Test
    fun aSavedIdComesBackAfterARestart() =
        runBlocking {
            hostId().write(ID)

            assertEquals(ID, hostId().read())
            assertEquals(listOf(saved), noBackup.listFiles()!!.toList())
        }

    @Test
    fun whatTheFileHoldsIsGivenAsItIs() =
        runBlocking {
            for (content in listOf("", "not a host id", "$ID\n")) {
                hostId().write(content)
                assertEquals(content, hostId().read())
            }
        }

    @Test
    fun anIdThatCannotBeReadIsAFailureNotAMissingId() {
        // A directory in its place: there, and not readable.
        assertTrue(saved.mkdirs())

        assertThrows(IOException::class.java) { runBlocking { hostId().read() } }
    }

    @Test
    fun aFailedSaveThrowsAndLeavesTheSavedId() {
        runBlocking { hostId().write(ID) }
        // The new content cannot be written next to the file.
        assertTrue(File(noBackup, "chatgpt-host-id.tmp").mkdirs())

        assertThrows(IOException::class.java) { runBlocking { hostId().write(OTHER_ID) } }

        assertEquals(ID, saved.readText())
    }

    @Test
    fun theFileIsReachedOnTheIoThreadOnly() =
        runBlocking {
            for (call in listOf<Pair<String, suspend (HostIdFile) -> Unit>>(
                "read" to { it.read() },
                "write" to { it.write(ID) },
            )) {
                val threads = mutableListOf<String>()
                val directory =
                    lazy {
                        threads += Thread.currentThread().name
                        noBackup
                    }
                val file = HostIdFile(directory, io)
                assertEquals("made, before ${call.first}", emptyList<String>(), threads)
                call.second(file)
                assertEquals(call.first, listOf(true), threads.map { it.startsWith(IO_THREAD) })
            }
        }

    private companion object {
        const val IO_THREAD = "host-id-io"
        const val ID = "made-up-host-id-1"
        const val OTHER_ID = "made-up-host-id-2"
    }
}
