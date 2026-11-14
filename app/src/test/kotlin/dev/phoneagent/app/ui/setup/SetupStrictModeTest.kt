package dev.phoneagent.app.ui.setup

import android.app.Application
import android.os.Looper
import android.os.StrictMode
import android.os.strictmode.DiskWriteViolation
import android.system.Os
import android.system.OsConstants
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.setup.AndroidFacts
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.setup.SetupMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The setup page as MainActivity makes and draws it, on the main thread under a policy that ends
 * the process on disk reads and writes: [AndroidFacts.of], [SetupMonitor.of], SetupViewModel's
 * factory, and SetupDestination's frames up to the first state. Not the whole activity: the chat
 * page writes on the main thread already (ModelServices, wp04 N10), outside this work.
 *
 * Under Robolectric, StrictMode sees only the I/O that goes through the framework (BlockGuardOs),
 * such as the directory a first SharedPreferences open makes; it does not see reads and writes made
 * with java.io directly. Hence a framework mkdir as the positive control, the plain [Application]
 * (no process start has opened the preferences before), and SetupWiringTest counting the opens.
 * No Timeout rule: it would run the test off the main thread, whose policy this is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SetupStrictModeTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val store = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun cleared() {
        store.clear()
        scope.cancel()
    }

    @Test
    fun `making the setup and drawing its page do no disk io on the main thread`() {
        assertEquals(Looper.getMainLooper().thread, Thread.currentThread())
        val control = File(app.cacheDir, "strictmode-control").path
        val extras = MutableCreationExtras().apply { set(APPLICATION_KEY, app) }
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
                AndroidFacts.of(app, SetupConfig())
                SetupMonitor.of(app, scope)
                val viewModel = ViewModelProvider.create(store, SetupViewModel.Factory, extras)[SetupViewModel::class]
                compose.setContent { SetupDestination(viewModel) }
                compose.waitUntil(WAIT_MS) { viewModel.state.value != null }
                compose.waitForIdle()
                runCatching { Os.mkdir(control, OsConstants.S_IRWXU) }.exceptionOrNull()
            } finally {
                StrictMode.setThreadPolicy(old)
            }
        assertTrue("the policy was not in force: $died", died?.cause is DiskWriteViolation)
    }
}

private const val WAIT_MS = 10_000L
