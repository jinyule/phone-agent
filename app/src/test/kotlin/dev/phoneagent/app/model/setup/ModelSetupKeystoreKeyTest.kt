package dev.phoneagent.app.model.setup

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.KeystoreCipher
import dev.phoneagent.app.model.credential.SoftwareSlot
import dev.phoneagent.app.model.credential.credentialsDir
import dev.phoneagent.app.model.credential.storedKeysIn
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.model.Credential
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.ProviderException

/**
 * A key typed again on API 30, where the Keystore key that sealed the saved keys may read as
 * missing: "test and save" tells that apart from every other Keystore failure.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class ModelSetupKeystoreKeyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val settingsFile get() = File(files, ModelSettingsFile.NAME)
    private val slot = SoftwareSlot()
    private val services by lazy {
        ModelServices(
            files,
            noBackup,
            KeystoreCipher(KeystoreCipher.ALIAS, slot) { storedKeysIn(credentialsDir(noBackup)) },
            passingAnthropicChecks(),
        )
    }
    private val saved = SettingsFixtures.anthropic()
    private val form = ProviderForm.of(saved).copy(apiKey = NEW_KEY)

    /** The settings and their key stored and loaded. */
    private fun withSavedKey() {
        ModelSettingsFile(settingsFile).save(saved)
        services.credentials.put(SettingsFixtures.CLAUDE_REF, OLD_KEY)
        runBlocking { services.reload() }
    }

    private fun save(): SetupOutcome = runBlocking { services.testAndSave(form) }

    @Test
    fun aKeystoreKeyThatReadsAsMissingWhileKeysAreSavedIsAFailureOfItsOwn() {
        withSavedKey()
        slot.delete()
        val settings = settingsFile.readBytes()

        val outcome = save()

        assertEquals(SaveFailure.SEALING_KEY_MISSING, (outcome as? SetupOutcome.NotSaved)?.what)
        assertEquals(settings.toList(), settingsFile.readBytes().toList())
        assertEquals(saved, (services.state.value as SettingsState.Ready).settings)
        assertEquals(1, slot.creates)
    }

    @Test
    fun aKeystoreThatFailsForNowIsTheKeyFailureAndTheSavedKeyReadsOnceItIsBack() {
        withSavedKey()
        slot.lookupFailure = ProviderException("synthetic keystore failure")

        val outcome = save()
        slot.lookupFailure = null

        assertEquals(SaveFailure.KEY, (outcome as? SetupOutcome.NotSaved)?.what)
        assertEquals(CredentialStatus.PRESENT, services.credentials.status(SettingsFixtures.CLAUDE_REF))
        assertEquals(
            OLD_KEY,
            runBlocking {
                services.credentials.secret(Credential.ApiKey(SettingsFixtures.CLAUDE_REF), rejected = null)
            }?.value,
        )
        assertEquals(1, slot.creates)
    }

    private companion object {
        const val OLD_KEY = "sk-test-not-a-real-key-1"
        const val NEW_KEY = "sk-test-not-a-real-key-2"
    }
}
