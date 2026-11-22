package dev.phoneagent.app.debug

import dev.phoneagent.core.agent.RetryInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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

    private companion object {
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
    }
}
