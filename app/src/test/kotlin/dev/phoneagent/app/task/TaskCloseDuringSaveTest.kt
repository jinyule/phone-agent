package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.AnthropicCheck
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.VerifiedCapability.TOOL_CALL
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Closing a task while "test and save" is still checking a provider: the chat lets go of the task,
 * the slot is free for a computer's task, and the task's replaced key goes, all before the check
 * ends; the key the settings use stays readable throughout.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class TaskCloseDuringSaveTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val old = SettingsFixtures.CLAUDE_REF
    private val form =
        ProviderForm.start(null).copy(
            baseUrl = AnthropicPresets.OFFICIAL_BASE_URL,
            protocol = ModelProtocol.ANTHROPIC_MESSAGES,
            mainModel = AnthropicPresets.MAIN_MODEL.value,
            apiKey = "sk-test-new-not-a-real-key",
        )

    /** What the chat, the slot and the two keys were while the check waited. */
    private data class WhileChecking(
        val shown: TaskId?,
        val computerClaimed: Boolean,
        val replacedKey: CredentialStatus,
        val savedKey: CredentialStatus,
    )

    /** An Anthropic check that passes, records the key it was given and, once [holding], waits for [proceed]. */
    private class HeldChecks {
        val arrived = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var holding = false
        val sent = mutableListOf<String?>()
        val checks =
            ProviderChecks(anthropic = { resolver ->
                AnthropicCheck { profile, model, capabilities, _ ->
                    sent += resolver.secret(profile.credential, rejected = null)?.value
                    if (holding) {
                        arrived.complete(Unit)
                        withTimeout(WAIT_MS) { proceed.await() }
                    }
                    AnthropicProbeResult.Passed(
                        models = null,
                        capabilities = capabilities.copy(verified = capabilities.verified + TOOL_CALL),
                        candidateListed = null,
                        settings = AnthropicSettings.defaultsFor(profile, model),
                    )
                }
            })
    }

    @Test
    fun newTaskLetsGoOfTheTaskAndItsReplacedKeyWhileASaveIsStillChecking() =
        runTest {
            val held = HeldChecks()
            val io = StandardTestDispatcher(testScheduler)
            val services = ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher(), held.checks, io)
            services.credentials.put(old, "sk-test-old-not-a-real-key")
            ModelSettingsFile(File(context.filesDir, ModelSettingsFile.NAME)).save(SettingsFixtures.anthropic())
            services.reload()

            // A real task holding the key, shown by the chat; its run (a fake) has stopped.
            val launcher = AppTaskLauncher(context, services, work = io, io = io)
            val local = launcher.start(backgroundScope, TaskOptions(planned = false))
            val runtime = FakeRuntime(local.runtime.id)
            val tasks = TaskController(backgroundScope) { _, _ -> StartedTask(local.session, runtime) }
            tasks.serve(FakeExternal())
            tasks.send("phone command")
            runCurrent()
            assertEquals(local.runtime.id, tasks.view.value.task)
            runtime.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            // A new key replaces the task's; the task alone keeps the old one.
            val saved = (services.testAndSave(form) as SetupOutcome.Saved).settings.refs().single()
            assertEquals(CredentialStatus.PRESENT, services.credentials.status(old))

            // A blank key checks the saved one again, and the check waits.
            held.holding = true
            val saving = async { services.testAndSave(form.copy(apiKey = "")) }
            val seen =
                try {
                    withTimeout(WAIT_MS) { held.arrived.await() }
                    tasks.newTask()
                    runCurrent()
                    val computer = FakeTask(id = TaskId("test-computer-task"))
                    WhileChecking(
                        tasks.view.value.task,
                        withTimeout(WAIT_MS) { tasks.claimForClient(computer.id, computer) },
                        services.credentials.status(old),
                        services.credentials.status(saved),
                    )
                } finally {
                    held.proceed.complete(Unit)
                }
            assertTrue(saving.await() is SetupOutcome.Saved)
            assertEquals(listOf(form.apiKey, form.apiKey), held.sent)
            assertEquals(WhileChecking(null, true, CredentialStatus.MISSING, CredentialStatus.PRESENT), seen)
            assertEquals(CredentialStatus.PRESENT, services.credentials.status(saved))
        }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
