package dev.phoneagent.app.model

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.KeystoreCipher
import dev.phoneagent.app.model.credential.SealingKeyMissing
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.credential.SoftwareSlot
import dev.phoneagent.app.model.credential.chatGptVaultDir
import dev.phoneagent.app.model.credential.storedKeysIn
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.ProviderException

/**
 * Clearing the saved API keys: the way out on API 30 once the Keystore key that sealed them is gone
 * for good, which a save cannot tell from a key the Keystore failed to reach.
 */
@RunWith(AndroidJUnit4::class)
class ModelServicesClearKeysTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val keyDir get() = File(noBackup, "credentials")
    private val settingsFile get() = File(files, ModelSettingsFile.NAME)
    private val slot = SoftwareSlot()
    private val keystoreServices by lazy {
        ModelServices(files, noBackup, KeystoreCipher(KeystoreCipher.ALIAS, slot) { storedKeysIn(keyDir) })
    }

    /** [services] with the settings and their key stored and loaded. */
    private fun withSavedKey(services: ModelServices): ModelServices {
        settingsFile.writeText(ModelSettingsFile.encode(SettingsFixtures.settings()))
        services.credentials.put(SettingsFixtures.REF, OLD_KEY)
        runBlocking { services.reload() }
        return services
    }

    /** The settings loaded with their key missing. */
    private val noKey =
        SettingsState.Ready(SettingsFixtures.settings(), mapOf(SettingsFixtures.DEEPSEEK to CredentialStatus.MISSING))

    private fun keyFiles(): List<String> = keyDir.listFiles().orEmpty().map { it.name }

    @Test
    @Config(sdk = [30])
    fun onApi30AKeyEnteredAgainIsStoredOnceTheSavedKeysAreCleared() {
        val services = withSavedKey(keystoreServices)
        // A sign-in record the vault knows, sealed by the key about to go, and a file it does not.
        val records = ChatGptVaultFiles(chatGptVaultDir(noBackup), services.credentials.cipher)
        records.store(SIGN_IN, "synthetic-sign-in".toByteArray())
        val vaultDir = chatGptVaultDir(noBackup)
        File(vaultDir, "synthetic-record.bin").writeBytes(byteArrayOf(1, 2, 3))
        val vault = vaultDir.listFiles().orEmpty().associate { it.name to it.readBytes().toList() }
        val settings = settingsFile.readBytes()
        slot.delete()
        var keystoreDeletes = 0
        slot.beforeDelete = { keystoreDeletes++ }
        val again = SecretRef("api-key/deepseek/again")
        val refused = runCatching { services.credentials.put(again, NEW_KEY) }

        val cleared = runBlocking { services.clearKeys() }
        val stored = runCatching { services.credentials.put(again, NEW_KEY) }

        assertEquals(SealingKeyMissing::class.java, refused.exceptionOrNull()?.javaClass)
        assertEquals(
            ResetResult(
                noKey,
                emptySet(),
            ),
            cleared,
        )
        assertEquals(cleared.state, services.state.value)
        assertEquals(Result.success(Unit), stored)
        assertEquals(CredentialStatus.PRESENT, services.credentials.status(again))
        assertEquals(listOf(2, 0), listOf(slot.creates, keystoreDeletes))
        assertEquals(settings.toList(), settingsFile.takeIf(File::isFile)?.readBytes()?.toList())
        // Byte for byte: their key is gone, so the record cannot be opened to compare.
        assertEquals(listOf(2, setOf(SIGN_IN)), listOf(vault.size, records.refs()))
        assertEquals(
            vault,
            vault.mapValues { (name, _) ->
                File(vaultDir, name).takeIf(File::isFile)?.readBytes()?.toList()
            },
        )
    }

    /** A Keystore that fails for now, its key still there, is not taken for a key that is gone. */
    @Test
    @Config(sdk = [30])
    fun onApi30AKeystoreThatFailsForNowIsAnotherFailureAndTheSavedKeyStays() {
        val services = withSavedKey(keystoreServices)
        slot.lookupFailure = ProviderException("synthetic keystore failure")
        val refused = runCatching { services.credentials.put(SecretRef("api-key/deepseek/again"), NEW_KEY) }
        slot.lookupFailure = null

        assertEquals(ProviderException::class.java, refused.exceptionOrNull()?.javaClass)
        assertEquals(CredentialStatus.PRESENT, services.credentials.status(SettingsFixtures.REF))
        assertEquals(1, slot.creates)
    }

    @Test
    fun clearingTheKeysDeletesTheOnesOpenTasksHoldAndKeepsTheSettings() {
        val services = withSavedKey(ModelServices(files, noBackup, SoftwareCipher()))
        val other = SecretRef("api-key/deepseek/unused")
        services.credentials.put(other, NEW_KEY)
        val held = checkNotNull(runBlocking { services.takeTaskSettings() }?.key)

        val cleared = runBlocking { services.clearKeys() }
        val left = keyFiles()
        runBlocking { held.release() }

        assertEquals(
            listOf(
                ResetResult(
                    noKey,
                    emptySet(),
                ),
                emptyList<String>(),
                CredentialStatus.MISSING,
            ),
            listOf(cleared, left, services.credentials.status(other)),
        )
        assertEquals(SettingsFixtures.settings(), (runBlocking { services.reload() } as SettingsState.Ready).settings)
    }

    @Test
    fun aClearThatCannotDeleteTheKeysSaysKeysAreLeftAndALaterClearDeletesThem() {
        val services = withSavedKey(ModelServices(files, noBackup, SoftwareCipher()))
        val path = keyDir.toPath()
        val before = Files.getPosixFilePermissions(path)
        // Listed, but neither written nor searched: no key in it can be deleted.
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ))
        val stuck =
            try {
                runBlocking { services.clearKeys() }
            } finally {
                Files.setPosixFilePermissions(path, before)
            }
        val leftThen = keyFiles().size
        val again = runBlocking { services.clearKeys() }

        assertEquals(
            listOf(setOf(ResetLeftover.KEYS), 1, emptySet<ResetLeftover>(), 0),
            listOf(stuck.left, leftThen, again.left, keyFiles().size),
        )
    }

    /**
     * The holds go with the keys: a key an open task held, which a clear could not delete and the
     * settings no longer name, goes with the next load.
     */
    @Test
    fun aKeyAnOpenTaskHeldThatAClearLeftGoesWithTheNextLoad() {
        val services = withSavedKey(ModelServices(files, noBackup, SoftwareCipher()))
        val held = checkNotNull(runBlocking { services.takeTaskSettings() }?.key)
        val next = SecretRef("api-key/deepseek/next")
        val nextProvider =
            SettingsFixtures.provider(SettingsFixtures.profile.copy(credential = Credential.ApiKey(next)))
        settingsFile.writeText(ModelSettingsFile.encode(SettingsFixtures.settings(listOf(nextProvider))))
        services.credentials.put(next, NEW_KEY)
        runBlocking { services.reload() }
        val path = keyDir.toPath()
        val before = Files.getPosixFilePermissions(path)
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ))
        val stuck =
            try {
                runBlocking { services.clearKeys() }
            } finally {
                Files.setPosixFilePermissions(path, before)
            }

        runBlocking { services.reload() }
        val heldKey = services.credentials.status(SettingsFixtures.REF)
        runBlocking { held.release() }

        assertEquals(
            listOf(setOf(ResetLeftover.KEYS), CredentialStatus.MISSING, CredentialStatus.PRESENT),
            listOf(stuck.left, heldKey, services.credentials.status(next)),
        )
    }

    private companion object {
        const val OLD_KEY = "sk-test-not-a-real-key-1"
        const val NEW_KEY = "sk-test-not-a-real-key-2"
        val SIGN_IN = SecretRef("chatgpt/synthetic-sign-in")
    }
}
