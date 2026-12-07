package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.ResetLeftover
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.agent.LoopEvent
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskCredentialTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cipher = SoftwareCipher()
    private val services = ModelServices(context.filesDir, context.noBackupFilesDir, cipher)
    private val launcher = AppTaskLauncher(context, services)
    private val unplanned = TaskOptions(planned = false)

    private suspend fun save(
        provider: FakeProvider,
        key: String,
    ): SecretRef {
        val form = ProviderForm.start(null).copy(baseUrl = provider.baseUrl, apiKey = key, mainModel = "main-model")
        return (services.testAndSave(form) as SetupOutcome.Saved).settings.refs().single()
    }

    private suspend fun TaskRuntime.command(
        provider: FakeProvider,
        key: String,
    ) = coroutineScope {
        val before = provider.requests.size
        provider.trialBody = TASK_REPLY
        try {
            val turn =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(TIMEOUT_MS) {
                        events
                            .filterIsInstance<LoopEvent.Recorded>()
                            .map { it.record.event }
                            .filterIsInstance<TurnEnded>()
                            .first()
                    }
                }
            followup(UserInput(listOf(Part.Text("say hello"))))
            assertEquals(TurnEndReason.COMPLETED, turn.await().reason)
            assertEquals(listOf("Bearer $key"), provider.requests.drop(before).map { it.authorization })
        } finally {
            provider.trialBody = null
        }
    }

    private suspend fun TaskRuntime.stopAndWait() {
        stop(StopCause.USER)
        withTimeout(TIMEOUT_MS) { phase.first { it is Phase.Stopped } }
    }

    @Test
    fun replacingAKeyKeepsTheOldTasksKeyUntilTheTaskCloses() =
        runBlocking {
            FakeProvider().use { provider ->
                val old = save(provider, OLD_KEY)
                val job = SupervisorJob()
                val scope = CoroutineScope(job)
                try {
                    val task = launcher.start(scope, unplanned)
                    val other = launcher.start(scope, unplanned)
                    task.runtime.command(provider, OLD_KEY)
                    val saved = save(provider, NEW_KEY)
                    services.reload()
                    assertEquals(
                        "an open task still uses its key",
                        CredentialStatus.PRESENT,
                        services.credentials.status(old),
                    )
                    assertEquals(CredentialStatus.PRESENT, services.credentials.status(saved))

                    task.runtime.command(provider, OLD_KEY)
                    task.runtime.stopAndWait()
                    val resumed = task.session.resume(scope)
                    resumed.command(provider, OLD_KEY)
                    resumed.stopAndWait()

                    val next = launcher.start(scope, unplanned)
                    next.runtime.command(provider, NEW_KEY)
                    job.cancelAndJoin()
                    task.session.close()
                    task.session.close()
                    assertEquals(
                        "the second task still uses its key",
                        CredentialStatus.PRESENT,
                        services.credentials.status(old),
                    )
                    other.session.close()
                    assertEquals(CredentialStatus.MISSING, services.credentials.status(old))
                    next.session.close()
                    assertEquals(CredentialStatus.PRESENT, services.credentials.status(saved))
                } finally {
                    job.cancelAndJoin()
                }
            }
        }

    @Test
    fun cancellingAnOpeningTaskReleasesTheKeyItTookBeforeTheSettingsChanged() =
        runBlocking {
            FakeProvider().use { provider ->
                val old = save(provider, OLD_KEY)
                val preparing = CompletableDeferred<Unit>()
                val steps =
                    StartSteps(prepare = {
                        preparing.complete(Unit)
                        awaitCancellation()
                    })
                val opening = async { AppTaskLauncher(context, services, steps = steps).start(this, TaskOptions()) }
                try {
                    withTimeout(TIMEOUT_MS) { preparing.await() }
                    save(provider, NEW_KEY)
                    assertEquals(CredentialStatus.PRESENT, services.credentials.status(old))
                } finally {
                    opening.cancelAndJoin()
                }
                assertEquals(CredentialStatus.MISSING, services.credentials.status(old))
            }
        }

    @Test
    fun resetDeletesBothKeysEvenWhenTasksHoldThem() =
        runBlocking {
            FakeProvider().use { provider ->
                val old = save(provider, OLD_KEY)
                val older = checkNotNull(services.takeTaskSettings()?.key)
                val saved = save(provider, NEW_KEY)
                val newer = checkNotNull(services.takeTaskSettings()?.key)
                assertEquals(CredentialStatus.PRESENT, services.credentials.status(old))
                assertEquals(emptySet<ResetLeftover>(), services.reset().left)
                assertEquals(CredentialStatus.MISSING, services.credentials.status(old))
                assertEquals(CredentialStatus.MISSING, services.credentials.status(saved))

                val afterReset = save(provider, OLD_KEY)
                older.release()
                newer.release()
                assertEquals(CredentialStatus.PRESENT, services.credentials.status(afterReset))
            }
        }

    @Test
    fun aFreshProcessLoadCollectsTheReplacedKeysOfTasksItCannotResume() =
        runBlocking {
            FakeProvider().use { provider ->
                val old = save(provider, OLD_KEY)
                val held = checkNotNull(services.takeTaskSettings()?.key)
                val saved = save(provider, NEW_KEY)
                assertEquals(CredentialStatus.PRESENT, services.credentials.status(old))

                val restarted = ModelServices(context.filesDir, context.noBackupFilesDir, cipher)
                restarted.reload()
                assertEquals(CredentialStatus.MISSING, restarted.credentials.status(old))
                assertEquals(CredentialStatus.PRESENT, restarted.credentials.status(saved))
                held.release()
            }
        }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val OLD_KEY = "sk-test-old-not-a-real-key"
        const val NEW_KEY = "sk-test-new-not-a-real-key"
        const val TASK_REPLY =
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n"
    }
}
