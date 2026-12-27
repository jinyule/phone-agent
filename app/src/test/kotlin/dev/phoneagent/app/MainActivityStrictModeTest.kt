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
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * MainActivity's first frame, on the main thread under a policy that ends the process on disk
 * reads and writes: the four view models its frame makes (chat, model settings, ChatGPT, setup), the chat
 * page they draw, and the first load of the model settings they start, which must end ready and
 * not in the settings view model's failure handler. The files and no-backup directories are made
 * on first use, so a plain [Application] (no process start has used them) makes the first use
 * visible.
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
        val services = ModelServices.of(app)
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
                    compose.waitUntil(LOAD_TIMEOUT_MS) {
                        services.state.value != SettingsState.Loading || settingsFailures().isNotEmpty()
                    }
                    assertEquals(emptyList<String>(), settingsFailures())
                    assertTrue("${services.state.value}", services.state.value is SettingsState.Ready)
                }
                runCatching { Os.mkdir(control, OsConstants.S_IRWXU) }.exceptionOrNull()
            } finally {
                StrictMode.setThreadPolicy(old)
            }
        assertTrue("the policy was not in force: $died", died?.cause is DiskWriteViolation)
    }

    /** What the model settings view model's failure handler logged. */
    private fun settingsFailures(): List<String> = ShadowLog.getLogsForTag(SETTINGS_TAG).map { it.msg }
}

private const val SETTINGS_TAG = "PhoneAgentSettings"
private const val LOAD_TIMEOUT_MS = 5_000L
