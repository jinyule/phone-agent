package dev.phoneagent.app.model

import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.Sealed
import dev.phoneagent.app.model.credential.SecretCipher
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A load holds the lock until its settings I/O finishes, and a save that arrived meanwhile keeps
 * its new key. Scheduling the read separately lets the save reach the held lock.
 *
 * While a save checks its provider ([FakeProvider.holdTrials]), a task that opens waits for it,
 * and a task that closes does not; neither a release nor a queued reset deletes what the save keeps
 * or misses what it replaces.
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

    private fun TestScope.services(): ModelServices =
        ModelServices(
            temp.newFolder("files"),
            temp.newFolder("no_backup"),
            SoftwareCipher(),
            io = StandardTestDispatcher(testScheduler),
        )

    private fun form(key: String): ProviderForm =
        ProviderForm.start(null).copy(baseUrl = provider.baseUrl, apiKey = key, mainModel = "main-model")

    private fun refOf(outcome: SetupOutcome): SecretRef = (outcome as SetupOutcome.Saved).settings.refs().single()

    @Test
    fun aTaskOpeningWhileASaveIsCheckingWaitsForItAndTakesTheNewKey() =
        runTest {
            val services = services()
            val old = refOf(services.testAndSave(form(OLD_KEY)))
            val hold = provider.holdTrials()
            val saving = async { services.testAndSave(form(NEW_KEY)) }
            hold.arrival.await()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { services.takeTaskSettings() }
            testScheduler.runCurrent()
            val waited = !opening.isCompleted
            hold.release()
            val saved = refOf(saving.await())
            val taken = checkNotNull(opening.await()?.key)
            assertEquals(
                listOf(true, saved, CredentialStatus.MISSING, CredentialStatus.PRESENT),
                listOf(waited, taken.ref, services.credentials.status(old), services.credentials.status(saved)),
            )
            taken.release()
        }

    @Test
    fun aReleaseWhileASaveIsCheckingReturnsAtOnceAndTheSaveDeletesTheReleasedKey() =
        runTest {
            val services = services()
            val old = refOf(services.testAndSave(form(OLD_KEY)))
            val held = checkNotNull(services.takeTaskSettings()?.key)
            val hold = provider.holdTrials()
            val saving = async { services.testAndSave(form(NEW_KEY)) }
            hold.arrival.await()
            val releasing = async(start = CoroutineStart.UNDISPATCHED) { held.release() }
            testScheduler.runCurrent()
            val releasedAtOnce = releasing.isCompleted
            // Still the key of the settings on disk until the save replaces them.
            val whileChecking = services.credentials.status(old)
            hold.release()
            val saved = refOf(saving.await())
            releasing.await()
            assertEquals(
                listOf(true, CredentialStatus.PRESENT, CredentialStatus.MISSING, CredentialStatus.PRESENT),
                listOf(
                    releasedAtOnce,
                    whileChecking,
                    services.credentials.status(old),
                    services.credentials.status(saved),
                ),
            )
        }

    @Test
    fun aReleaseFinishesWhileATaskOpeningWaitsForASaveCheck() =
        runTest {
            val services = services()
            val old = refOf(services.testAndSave(form(OLD_KEY)))
            val held = checkNotNull(services.takeTaskSettings()?.key)
            val hold = provider.holdTrials()
            val saving = async { services.testAndSave(form(NEW_KEY)) }
            hold.arrival.await()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { services.takeTaskSettings() }
            val releasing = async(start = CoroutineStart.UNDISPATCHED) { held.release() }
            testScheduler.runCurrent()
            val releasedWhileChecking = releasing.isCompleted
            val openingWaited = !opening.isCompleted

            // Unblock a release if the waiting task is holding the key lock.
            if (!releasedWhileChecking) opening.cancel()
            hold.release()
            val saved = refOf(saving.await())
            releasing.await()
            assertTrue("release finishes while the provider check is held", releasedWhileChecking)
            assertTrue("the opening task waits for the save", openingWaited)
            val taken = checkNotNull(opening.await()?.key)
            assertEquals(saved, taken.ref)
            assertEquals(CredentialStatus.MISSING, services.credentials.status(old))
            assertEquals(CredentialStatus.PRESENT, services.credentials.status(saved))
            taken.release()
        }

    @Test
    fun aReleaseWhileASaveThatKeepsTheStoredKeyIsCheckingKeepsThatKey() =
        runTest {
            val services = services()
            val kept = refOf(services.testAndSave(form(OLD_KEY)))
            val held = checkNotNull(services.takeTaskSettings()?.key)
            val hold = provider.holdTrials()
            val saving = async { services.testAndSave(form("")) }
            hold.arrival.await()
            val releasing = async(start = CoroutineStart.UNDISPATCHED) { held.release() }
            testScheduler.runCurrent()
            val whileChecking = services.credentials.status(kept)
            hold.release()
            val saved = refOf(saving.await())
            releasing.await()
            assertEquals(
                listOf(CredentialStatus.PRESENT, kept, CredentialStatus.PRESENT),
                listOf(whileChecking, saved, services.credentials.status(kept)),
            )
        }

    @Test
    fun aResetQueuedBehindASaveThatIsCheckingDeletesTheKeyOfATaskOpenedInBetween() =
        runTest {
            val services = services()
            val old = refOf(services.testAndSave(form(OLD_KEY)))
            val hold = provider.holdTrials()
            val saving = async { services.testAndSave(form(NEW_KEY)) }
            hold.arrival.await()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { services.takeTaskSettings() }
            val resetting = async(start = CoroutineStart.UNDISPATCHED) { services.reset() }
            testScheduler.runCurrent()
            hold.release()
            val saved = refOf(saving.await())
            val left = resetting.await().left
            val taken = checkNotNull(opening.await()?.key)
            val seen = listOf(taken.ref, left, services.credentials.status(old), services.credentials.status(saved))
            // The hold the reset dropped is let go of later, after the next save.
            val again = refOf(services.testAndSave(form(OLD_KEY)))
            taken.release()
            assertEquals(
                listOf(saved, emptySet<ResetLeftover>(), CredentialStatus.MISSING, CredentialStatus.MISSING),
                seen,
            )
            assertEquals(CredentialStatus.PRESENT, services.credentials.status(again))
        }

    /**
     * A release that arrives while a passed save is writing (here: reading its new key back to
     * publish it) waits for those writes: it never deletes the new key the settings are about to use.
     */
    @Test
    fun aReleaseWaitsForTheWritesOfASave() {
        val gated = GatedCipher()
        val io = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        val services =
            ModelServices(temp.newFolder("files"), temp.newFolder("no_backup"), gated, io = io.asCoroutineDispatcher())
        try {
            runBlocking {
                val old = refOf(services.testAndSave(form(OLD_KEY)))
                val held = checkNotNull(services.takeTaskSettings()?.key)
                gated.holdNextOpen()
                // Not on this thread, which waits for the save to read its key back.
                val saving = async(caller.asCoroutineDispatcher()) { services.testAndSave(form(NEW_KEY)) }
                assertTrue("the save reads its new key back", gated.opening.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val releasing = launch(start = CoroutineStart.UNDISPATCHED) { held.release() }
                gated.proceed.countDown()
                val saved = withTimeout(WAIT_SECONDS * 1_000) { refOf(saving.await()) }
                withTimeout(WAIT_SECONDS * 1_000) { releasing.join() }
                assertEquals(
                    listOf(CredentialStatus.MISSING, CredentialStatus.PRESENT),
                    listOf(services.credentials.status(old), services.credentials.status(saved)),
                )
            }
        } finally {
            gated.proceed.countDown()
            io.shutdown()
            caller.shutdown()
        }
    }

    /** A [SoftwareCipher] whose next open, once [holdNextOpen] is called, waits for [proceed]. */
    private class GatedCipher(
        private val inner: SoftwareCipher = SoftwareCipher(),
    ) : SecretCipher by inner {
        val opening = CountDownLatch(1)
        val proceed = CountDownLatch(1)

        @Volatile private var holding = false

        fun holdNextOpen() {
            holding = true
        }

        override fun open(
            sealed: Sealed,
            aad: ByteArray,
        ): ByteArray {
            if (holding) {
                holding = false
                opening.countDown()
                check(proceed.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "never let go" }
            }
            return inner.open(sealed, aad)
        }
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
        const val WAIT_SECONDS = 10L
    }
}
