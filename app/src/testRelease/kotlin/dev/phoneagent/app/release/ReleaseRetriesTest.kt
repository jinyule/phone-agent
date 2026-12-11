package dev.phoneagent.app.release

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.task.AppTaskLauncher
import dev.phoneagent.app.task.TaskOptions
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
import java.math.BigInteger
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

/**
 * Release builds' tasks retry as the product does, whatever a debug build left in the app's files:
 * here a saved count of 0 paired with the SHA-256 fingerprint of the saved settings, which a debug
 * build would follow.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseRetriesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val provider = FakeProvider().apply { retryAfter = "0" }
    private val settings: ModelSettings =
        SettingsFixtures.local.copy(baseUrl = provider.baseUrl).let { profile ->
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, SettingsFixtures.MAIN)),
            )
        }
    private val job = SupervisorJob()

    @Before
    fun leaveADebugCount() {
        val left = File(context.noBackupFilesDir, "debug/retries")
        checkNotNull(left.parentFile).mkdirs()
        left.writeText("0 ${fingerprintOf(settings)}")
    }

    @After
    fun stop() {
        runBlocking { job.cancelAndJoin() }
        provider.close()
    }

    @Test
    fun aReleaseBuildNeverOverridesTheRetries() {
        val override = runBlocking { withRetryOverride(context, { "models" }) { settings } }
        assertEquals("models" to null, override)
    }

    @Test
    fun aReleaseBuildsTaskRetriesARateLimitAsTheProductDoes() {
        ModelSettingsFile(File(context.filesDir, ModelSettingsFile.NAME)).save(settings)
        provider.trialStatus = RATE_LIMITED
        val events =
            runBlocking {
                val services = ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher())
                val task = AppTaskLauncher(context, services).start(CoroutineScope(job), TaskOptions())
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

    private fun fingerprintOf(settings: ModelSettings): String {
        val text = ModelSettingsFile.encode(settings).toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(text)
        return BigInteger(1, digest).toString(HEX).padStart(FINGERPRINT_DIGITS, '0')
    }

    private companion object {
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
        const val RATE_LIMITED = 429
        const val POLL_MS = 20L
        const val HEX = 16
        const val FINGERPRINT_DIGITS = 64
        val WAIT = 20.seconds
    }
}
