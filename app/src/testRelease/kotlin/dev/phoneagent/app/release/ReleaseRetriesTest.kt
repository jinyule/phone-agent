package dev.phoneagent.app.release

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.task.AppTaskLauncher
import dev.phoneagent.app.task.withRetryOverride
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Release builds' tasks retry as the product does, whatever a debug build left in the app's files:
 * here a saved count of 0, which a debug build would follow.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseRetriesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val provider = FakeProvider().apply { retryAfter = "0" }
    private val job = SupervisorJob()

    @Before
    fun leaveADebugCount() {
        val left = File(context.noBackupFilesDir, "debug/retries")
        checkNotNull(left.parentFile).mkdirs()
        left.writeText("0")
    }

    @After
    fun stop() {
        runBlocking { job.cancelAndJoin() }
        provider.close()
    }

    @Test
    fun aReleaseBuildNeverOverridesTheRetries() {
        val override = runBlocking { withRetryOverride(context, { "models" }) { SettingsFixtures.settings() } }
        assertEquals("models" to null, override)
    }

    @Test
    fun aReleaseBuildsTaskRetriesARateLimitAsTheProductDoes() {
        val profile = SettingsFixtures.local.copy(baseUrl = provider.baseUrl)
        val settings =
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, SettingsFixtures.MAIN)),
            )
        ModelSettingsFile(File(context.filesDir, ModelSettingsFile.NAME)).save(settings)
        provider.trialStatus = RATE_LIMITED
        val events =
            runBlocking {
                val services = ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher())
                val task = AppTaskLauncher(context, services).start(CoroutineScope(job))
                task.runtime.followup(UserInput(listOf(Part.Text("打开设置"))))
                withTimeout(WAIT) {
                    while (task.session
                            .log()
                            .records
                            .none { it.event is TurnEnded }
                    ) {
                        delay(POLL_MS)
                    }
                }
                task.session
                    .log()
                    .records
                    .map { it.event }
            }

        assertEquals(TurnEndReason.FAILED, events.filterIsInstance<TurnEnded>().single().reason)
        assertEquals(
            List(1 + PRODUCT) { ModelErrorKind.RATE_LIMITED },
            events.filterIsInstance<AssistantAttempt>().map { it.error },
        )
        assertEquals(1 + PRODUCT, provider.requests.size)
    }

    private companion object {
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
        const val RATE_LIMITED = 429
        const val POLL_MS = 20L
        val WAIT = 20.seconds
    }
}
