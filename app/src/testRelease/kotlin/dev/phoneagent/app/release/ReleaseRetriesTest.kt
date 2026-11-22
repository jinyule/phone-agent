package dev.phoneagent.app.release

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.withRetryOverride
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Release builds' tasks retry as the product does, whatever a debug build left in the app's files. */
@RunWith(AndroidJUnit4::class)
class ReleaseRetriesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun aReleaseBuildNeverOverridesTheRetries() {
        assertEquals("models" to null, runBlocking { withRetryOverride(context) { "models" } })
        val left = File(context.noBackupFilesDir, "debug/retries")
        checkNotNull(left.parentFile).mkdirs()
        left.writeText("0")
        assertEquals("models" to null, runBlocking { withRetryOverride(context) { "models" } })
    }
}
