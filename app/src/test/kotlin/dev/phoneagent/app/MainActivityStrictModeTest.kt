package dev.phoneagent.app

import android.app.Application
import android.os.Looper
import android.os.StrictMode
import android.os.strictmode.DiskWriteViolation
import android.system.Os
import android.system.OsConstants
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * MainActivity's first frame, on the main thread under a policy that ends the process on disk
 * reads and writes: the three view models its frame makes (chat, model settings, setup) and the
 * chat page they draw. The files and no-backup directories are made on first use,
 * so a plain [Application] (no process start has used them) makes the first use visible.
 *
 * Under Robolectric, StrictMode sees only the I/O that goes through the framework (BlockGuardOs),
 * such as the directory `getFilesDir` makes; it does not see java.io reads and writes. Hence a
 * framework mkdir as the positive control. No Timeout rule: it would run the test off the main
 * thread, whose policy this is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MainActivityStrictModeTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `the first frame does no disk io on the main thread`() {
        assertEquals(Looper.getMainLooper().thread, Thread.currentThread())
        val control = File(app.cacheDir, "strictmode-control").path
        val old = StrictMode.getThreadPolicy()
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy
                .Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .penaltyDeath()
                .build(),
        )
        val died =
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    compose.onNodeWithText(app.getString(R.string.chat_empty)).assertExists()
                    compose.waitForIdle()
                }
                runCatching { Os.mkdir(control, OsConstants.S_IRWXU) }.exceptionOrNull()
            } finally {
                StrictMode.setThreadPolicy(old)
            }
        assertTrue("the policy was not in force: $died", died?.cause is DiskWriteViolation)
    }
}
