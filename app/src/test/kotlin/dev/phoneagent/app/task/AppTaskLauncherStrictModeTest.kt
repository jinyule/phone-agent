package dev.phoneagent.app.task

import android.app.Application
import android.os.Looper
import android.os.StrictMode
import android.os.strictmode.DiskWriteViolation
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Making the launcher and starting a task on the main thread, under a policy that ends the process
 * on disk reads and writes: the chat's view model factory makes the launcher there, and a send
 * starts the task from the main thread. The settings live outside `filesDir`, so the launcher's
 * own use of `filesDir` (which creates it) is the first one.
 *
 * Under Robolectric, StrictMode sees only the I/O that goes through the framework (BlockGuardOs),
 * such as the directory `getFilesDir` makes, not the session files' java.nio reads and writes.
 * Hence a framework mkdir as the positive control.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppTaskLauncherStrictModeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    /** A keyless main model on a loopback port nothing listens on; the task is cancelled at once. */
    private val keyless: ModelSettings =
        ProviderProfile(
            id = ProviderId("custom"),
            displayName = "127.0.0.1",
            protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            baseUrl = "http://127.0.0.1:9/v1",
            credential = Credential.None,
        ).let { profile ->
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile = profile)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, SettingsFixtures.MAIN)),
            )
        }

    @Test
    fun `making the launcher and starting a task do no disk io on the main thread`() =
        runBlocking {
            assertEquals(Looper.getMainLooper().thread, Thread.currentThread())
            val settingsDir = File(app.cacheDir, "settings").apply { mkdirs() }
            val json = Json.encodeToString(serializer<ModelSettings>(), keyless)
            File(settingsDir, ModelSettingsFile.NAME).writeText(json)
            val services = ModelServices(settingsDir, File(app.cacheDir, "no-backup"), SoftwareCipher())
            assertTrue(services.reload() is SettingsState.Ready)
            assertFalse("filesDir is not made yet", File(app.dataDir, "files").exists())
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
            val job = SupervisorJob()
            val died =
                try {
                    AppTaskLauncher(app, services).start(CoroutineScope(job), TaskOptions())
                    runCatching { Os.mkdir(control, OsConstants.S_IRWXU) }.exceptionOrNull()
                } finally {
                    StrictMode.setThreadPolicy(old)
                    job.cancelAndJoin()
                }
            assertTrue("the policy was not in force: $died", died?.cause is DiskWriteViolation)
            assertTrue("the launcher made filesDir, off the main thread", File(app.dataDir, "files").isDirectory)
        }
}
