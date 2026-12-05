package dev.phoneagent.app.task

import android.app.Application
import android.content.ContextWrapper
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Where the launcher finds the sessions directory, seen through a context that records the thread
 * of every `getFilesDir`: not while it is made (the chat's view model factory makes it on the main
 * thread), and only on its I/O dispatcher once a task starts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppTaskLauncherDirectoryTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val seen = CopyOnWriteArrayList<String>()
    private val context =
        object : ContextWrapper(app) {
            override fun getFilesDir(): File {
                seen += threadName()
                return super.getFilesDir()
            }
        }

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
    fun `the launcher finds the sessions directory on its io dispatcher when a task starts, not when it is made`() =
        runBlocking {
            val settingsDir = File(app.cacheDir, "settings")
            ModelSettingsFile(File(settingsDir.apply { mkdirs() }, ModelSettingsFile.NAME)).save(keyless)
            val services = ModelServices(settingsDir, File(app.cacheDir, "no-backup"), SoftwareCipher())
            assertTrue(services.reload() is SettingsState.Ready)
            val pool = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
            val job = SupervisorJob()
            val made =
                try {
                    val launcher = AppTaskLauncher(context, services, io = pool.asCoroutineDispatcher())
                    seen.toList().also { launcher.start(CoroutineScope(job), TaskOptions()) }
                } finally {
                    job.cancelAndJoin()
                    pool.shutdown()
                }
            assertEquals(listOf(emptyList(), listOf(IO_THREAD)), listOf(made, seen.distinct()))
        }
}

private const val IO_THREAD = "launcher-io"

/** The current thread's name, without the coroutine that debug mode appends to it. */
private fun threadName(): String = Thread.currentThread().name.substringBefore(" @")
