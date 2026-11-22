package dev.phoneagent.app.debug

import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.agent.RetryInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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

/** The retry count the debug model configuration saves for the app's tasks. */
class DebugRetriesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val file by lazy { File(temp.root, "debug/retries") }
    private val retries by lazy { DebugRetries(file) }

    @Test
    fun nothingSavedIsTheProductsDefault() {
        assertNull(retries.read())
    }

    @Test
    fun aSavedCountReadsBackAndNoneDeletesIt() {
        retries.write(0)
        assertEquals(0, retries.read())
        retries.write(PRODUCT)
        assertEquals(PRODUCT, retries.read())
        retries.write(null)
        assertFalse(file.exists())
        assertNull(retries.read())
        retries.write(null)
        assertNull(retries.read())
    }

    @Test
    fun onlyCountsFromNoneToTheProductsAreSaved() {
        assertThrows(IllegalArgumentException::class.java) { retries.write(-1) }
        assertThrows(IllegalArgumentException::class.java) { retries.write(PRODUCT + 1) }
        assertFalse(file.exists())
    }

    @Test
    fun aFileThatHoldsNoCountFailsLoudly() {
        checkNotNull(file.parentFile).mkdirs()
        for (text in listOf("", "zero", "6", "-1", "1 ")) {
            file.writeText(text)
            val failure = assertThrows(text, IllegalStateException::class.java) { retries.read() }
            assertEquals("retries holds no retry count in 0..5", failure.message)
        }
    }

    @Test
    fun aCountThatIsThereButCannotBeReadIsNotTakenForNone() {
        checkNotNull(file.parentFile).mkdirs()
        SettingsFixtures.unreadable(file, "0")
        try {
            assertThrows(IOException::class.java) { retries.read() }
        } finally {
            check(file.setReadable(true, true))
        }
        assertTrue(file.delete())
        SettingsFixtures.directoryAt(file)
        assertThrows(IOException::class.java) { retries.read() }
    }

    @Test
    fun aDeleteThatIsRefusedFails() {
        checkNotNull(file.parentFile).mkdirs()
        SettingsFixtures.directoryAt(file)
        File(file, "kept").writeText("")
        assertThrows(IOException::class.java) { retries.write(null) }
        assertTrue(file.isDirectory)
    }

    @Test
    fun aRequestLeavesTheCountThatGoesWithTheSettingsItLeft() {
        retries.write(0)
        val left =
            listOf(
                Triple(false, NOT_SAVED, COUNT),
                Triple(false, SAVED, COUNT),
                Triple(false, NOT_SAVED, null),
                Triple(true, NOT_SAVED, OTHER),
                Triple(true, SAVED, OTHER),
                Triple(false, SAVED, null),
            ).map { (reset, outcome, count) ->
                runBlocking { retries.replace(reset, count) { outcome } }
                retries.read()
            }
        assertEquals(listOf(0, COUNT, COUNT, null, OTHER, null), left)
    }

    @Test
    fun aRequestThatFailsHalfwayLeavesAMarkUntilARequestSavesOrAResetEnds() {
        retries.write(1)
        runBlocking {
            retries.replace(reset = false, retries = 2) {
                assertTrue(retries.marked())
                assertThrows(IllegalStateException::class.java) { retries.read() }
                NOT_SAVED
            }
        }
        assertEquals(1 to false, retries.read() to retries.marked())
        assertThrows(IOException::class.java) {
            runBlocking { retries.replace(reset = false, retries = 2) { throw IOException("refused") } }
        }
        assertTrue(retries.marked())
        assertThrows(IllegalStateException::class.java) { retries.read() }
        runBlocking { retries.replace(reset = false, retries = 2) { NOT_SAVED } }
        assertTrue(retries.marked())
        runBlocking { retries.replace(reset = false, retries = 2) { SAVED } }
        assertEquals(2, retries.read())

        file.writeText("zero")
        runBlocking { retries.replace(reset = false, retries = 2) { NOT_SAVED } }
        assertTrue(retries.marked())
        runBlocking { retries.replace(reset = true, retries = COUNT) { NOT_SAVED } }
        assertEquals(null to false, retries.read() to retries.marked())
    }

    @Test
    fun aTaskOnTheSameFileWaitsWhileARequestRuns() {
        retries.write(1)
        runBlocking {
            val inside = CompletableDeferred<Unit>()
            val letGo = CompletableDeferred<Unit>()
            launch {
                retries.replace(reset = false, retries = COUNT) {
                    inside.complete(Unit)
                    letGo.await()
                    SAVED
                }
            }
            withTimeout(WAIT_MS) { inside.await() }
            supervisorScope {
                // A task that read the file now would see the mark and be refused: that ends it early too.
                val task = async { DebugRetries(File(file.path)).withCount { "models" } }
                withTimeoutOrNull(EARLY_MS) { task.join() }
                val early = task.isCompleted
                letGo.complete(Unit)
                assertFalse("a task read the count while a request ran", early)
                assertEquals("models" to COUNT, withTimeout(WAIT_MS) { task.await() })
            }
        }
    }

    private companion object {
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
        const val COUNT = 3
        const val OTHER = 2
        const val WAIT_MS = 10_000L
        const val EARLY_MS = 300L
        val NOT_SAVED: SetupOutcome = SetupOutcome.SettingsBroken
        val SAVED: SetupOutcome = SetupOutcome.Saved(SettingsFixtures.settings(), emptyList())
    }
}
