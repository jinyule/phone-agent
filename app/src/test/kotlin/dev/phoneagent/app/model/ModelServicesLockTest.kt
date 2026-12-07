package dev.phoneagent.app.model

import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A load holds the lock until its settings I/O finishes, and a save that arrived meanwhile keeps
 * its new key. Scheduling the read separately lets the save reach the held lock.
 */
class ModelServicesLockTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()

    @After
    fun stop() {
        provider.close()
    }

    @Test
    fun aSaveWaitsForALoadThatIsReadingAndKeepsItsNewKey() =
        runTest {
            val lock = ObservedMutex()
            val services =
                ModelServices(
                    temp.newFolder("files"),
                    temp.newFolder("no_backup"),
                    SoftwareCipher(),
                    io = StandardTestDispatcher(testScheduler),
                    lock = lock,
                )
            val custom = ProviderForm.start(null)
            val form = custom.copy(baseUrl = provider.baseUrl, apiKey = OLD_KEY, mainModel = "main-model")
            services.reload()
            services.testAndSave(form) as SetupOutcome.Saved

            // Start both calls before the scheduler releases the load's queued file read.
            val load = async(start = CoroutineStart.UNDISPATCHED) { services.reload() }
            val save = async(start = CoroutineStart.UNDISPATCHED) { services.testAndSave(form.copy(apiKey = NEW_KEY)) }
            val waited = lock.waiting.isCompleted
            load.await()
            val saved = save.await() as SetupOutcome.Saved
            val ref =
                (
                    saved.settings.providers
                        .single()
                        .profile.credential as Credential.ApiKey
                ).secretRef
            assertEquals(
                listOf(
                    true,
                    CredentialStatus.PRESENT,
                    SettingsState.Ready(saved.settings, mapOf(ProviderId("custom") to CredentialStatus.PRESENT)),
                ),
                listOf(waited, services.credentials.status(ref), services.reload()),
            )
        }

    @Test
    fun aTaskStartingAfterAQueuedResetCannotTakeTheSettingsBeingReplaced() =
        runTest {
            val services =
                ModelServices(
                    temp.newFolder("files"),
                    temp.newFolder("no_backup"),
                    SoftwareCipher(),
                    io = StandardTestDispatcher(testScheduler),
                )
            val form =
                ProviderForm
                    .start(
                        null,
                    ).copy(baseUrl = provider.baseUrl, apiKey = OLD_KEY, mainModel = "main-model")
            val old = (services.testAndSave(form) as SetupOutcome.Saved).settings.refs().single()
            val live = checkNotNull(services.takeTaskSettings()?.key)
            val hold = provider.holdTrials()
            val saving = async { services.testAndSave(form.copy(apiKey = NEW_KEY)) }
            hold.arrival.await()
            val resetting = async(start = CoroutineStart.UNDISPATCHED) { services.reset() }
            val opening = async(start = CoroutineStart.UNDISPATCHED) { services.takeTaskSettings() }
            try {
                assertFalse("reset waits for the save", resetting.isCompleted)
                assertFalse("opening waits for the reset", opening.isCompleted)
            } finally {
                hold.release()
            }
            val saved = (saving.await() as SetupOutcome.Saved).settings.refs().single()
            assertEquals(emptySet<ResetLeftover>(), resetting.await().left)
            assertNull(opening.await())
            assertEquals(CredentialStatus.MISSING, services.credentials.status(old))
            assertEquals(CredentialStatus.MISSING, services.credentials.status(saved))
            live.release()
        }

    /** A [Mutex] that says when a [lock] call finds it held by someone else. */
    private class ObservedMutex(
        private val inner: Mutex = Mutex(),
    ) : Mutex by inner {
        val waiting = CompletableDeferred<Unit>()

        override suspend fun lock(owner: Any?) {
            if (inner.isLocked) waiting.complete(Unit)
            inner.lock(owner)
        }
    }

    private companion object {
        const val OLD_KEY = "sk-test-old-not-a-real-key"
        const val NEW_KEY = "sk-test-new-not-a-real-key"
    }
}
