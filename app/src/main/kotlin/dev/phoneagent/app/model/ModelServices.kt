package dev.phoneagent.app.model

import android.content.Context
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.CredentialStore
import dev.phoneagent.app.model.credential.KeystoreCipher
import dev.phoneagent.app.model.credential.SecretCipher
import dev.phoneagent.app.model.credential.chatGptVaultDir
import dev.phoneagent.app.model.credential.credentialsDir
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsLoad
import dev.phoneagent.app.model.settings.SettingsProblem
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.app.model.settings.providerAt
import dev.phoneagent.app.model.setup.ModelSetup
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.setup.asSent
import dev.phoneagent.app.model.setup.keyInFields
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The model settings of the app process: the credential store, the settings file, "test and
 * save", and the current [state] that the UI and the debug injection share.
 *
 * Settings are in `filesDir`, keys in `noBackupFilesDir` (see [CredentialStore] for what happens
 * when settings arrive without their keys); ChatGPT sign-in records in a directory of their own
 * there ([chatGptVault]), sealed by `vaultCipher` (in the app, under a Keystore key of their own),
 * which nothing here deletes. Keys nobody references are deleted only after the settings loaded
 * successfully: while the file is broken, nothing is saved or deleted until an explicit [reset].
 * Settings in which a provider's readable key is part of its address, a header or a model name
 * ([keyInFields], as "test and save" checks a form) are broken too
 * ([SettingsProblemKind.KEY_IN_SETTINGS]): written before that check, or by hand, they would send
 * and show the key. A key that cannot be read is not compared; it is only asked for again.
 *
 * [reload], [reset] and [testAndSave] hold one [lock] from start to end, the state they publish
 * included: a load can never delete a key that a save running beside it has just written, and
 * the UI and the debug injection cannot interleave saves. A save publishes its settings as part
 * of its writes ([ModelSetup]), so cancelling it never leaves [state] behind what is on disk.
 *
 * Making it does no disk I/O, so view model factories may make it on the main thread: [filesDir]
 * and [noBackupDir] are resolved on [io] by the first load, save or key read (getting either
 * directory from a Context creates it when missing).
 */
@Suppress("LongParameterList") // The directories and ciphers the app wires; tests pass the rest, mostly by name.
internal class ModelServices(
    filesDir: Lazy<File>,
    noBackupDir: Lazy<File>,
    cipher: SecretCipher,
    checks: ProviderChecks = ProviderChecks(),
    vaultCipher: SecretCipher = cipher,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val lock: Mutex = Mutex(),
) {
    /** Services on directories that are already known, with the sign-in records sealed by [cipher] too. */
    constructor(
        filesDir: File,
        noBackupDir: File,
        cipher: SecretCipher,
        checks: ProviderChecks = ProviderChecks(),
        io: CoroutineDispatcher = Dispatchers.IO,
        lock: Mutex = Mutex(),
    ) : this(lazyOf(filesDir), lazyOf(noBackupDir), cipher, checks, cipher, io, lock)

    /** The keys. */
    val credentials: CredentialStore = CredentialStore(lazy { credentialsDir(noBackupDir.value) }, cipher, io)

    /** The ChatGPT sign-in records, apart from the keys. */
    val chatGptVault: ChatGptVaultFiles = ChatGptVaultFiles(lazy { chatGptVaultDir(noBackupDir.value) }, vaultCipher)

    private val file = ModelSettingsFile(lazy { File(filesDir.value, ModelSettingsFile.NAME) })
    private val setup = ModelSetup(credentials, file, checks, io)
    private val current = MutableStateFlow<SettingsState>(SettingsState.Loading)

    /** The settings as last loaded or saved. */
    val state: StateFlow<SettingsState> = current.asStateFlow()

    /** Reads the settings again, and on success deletes the keys they no longer use. */
    suspend fun reload(): SettingsState = lock.withLock { load() }

    private suspend fun load(): SettingsState =
        withContext(io) {
            val next =
                when (val load = file.load()) {
                    SettingsLoad.Empty -> ready(null)
                    is SettingsLoad.Loaded -> ready(load.settings)
                    is SettingsLoad.Broken -> SettingsState.Broken(load.problem)
                }
            current.value = next
            next
        }

    /**
     * "Test and save" of [form] against the current settings (loaded first if they never were);
     * publishes them when saved. While the settings are broken it does nothing and says
     * [SetupOutcome.SettingsBroken]. [onModel] is told which model is being checked, synchronously
     * on this service's I/O dispatcher, one call per model it checks, in order; the last call comes
     * before this returns.
     */
    suspend fun testAndSave(
        form: ProviderForm,
        onModel: (ModelId) -> Unit = {},
    ): SetupOutcome =
        lock.withLock {
            val now = current.value.takeUnless { it == SettingsState.Loading } ?: load()
            if (now is SettingsState.Broken) return@withLock SetupOutcome.SettingsBroken
            setup.testAndSave(form, (now as? SettingsState.Ready)?.settings, onModel) { saved ->
                current.value = ready(saved)
            }
        }

    /**
     * Deletes the settings and every key, then loads (finding none): the only way out of broken
     * settings. What could not be deleted is in [ResetResult.left]: a settings file that is still
     * there (deleting it failed) loads as before, its keys kept; keys left behind are retried by
     * the next load. ChatGPT sign-ins are not deleted here: [chatGptVault] keeps its records.
     */
    suspend fun reset(): ResetResult =
        lock.withLock {
            val settingsGone = withContext(io) { deleted(file) }
            val state = load()
            val keysGone =
                state !is SettingsState.Ready ||
                    withContext(io) { credentials.retainOnly(state.settings?.refs().orEmpty()) }
            ResetResult(
                state,
                setOfNotNull(
                    ResetLeftover.SETTINGS.takeUnless { settingsGone },
                    ResetLeftover.KEYS.takeUnless { keysGone },
                ),
            )
        }

    /** Whether [file] is gone after [ModelSettingsFile.reset]; one that cannot be deleted stays as it was. */
    private fun deleted(file: ModelSettingsFile): Boolean {
        try {
            file.reset()
        } catch (ignoredUndeletable: IOException) {
            // The settings stay and load as before; the reset's result says so instead of failing.
            return false
        }
        return true
    }

    /**
     * [settings] as loaded or saved, with each stored key's status; [SettingsProblemKind.KEY_IN_SETTINGS]
     * when a key is part of its provider's other fields ([keyInFields]). Each key is decrypted once
     * for both: one that cannot be read now is not compared, and is not shown usable either, so a
     * later load reads it again and compares it before it is.
     */
    private fun ready(settings: ModelSettings?): SettingsState {
        val keys = LinkedHashMap<ProviderId, CredentialStatus>()
        for ((index, provider) in settings?.providers.orEmpty().withIndex()) {
            val ref = (provider.profile.credential as? Credential.ApiKey)?.secretRef ?: continue
            val (status, leaking) = credentials.statusAnd(ref) { stored -> keyIn(provider, stored) }
            if (leaking) {
                return SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, providerAt(index)))
            }
            keys[provider.profile.id] = status
        }
        credentials.retainOnly(settings?.refs().orEmpty())
        return SettingsState.Ready(settings, keys)
    }

    /**
     * Whether [stored], [provider]'s key, is part of its address, a header or one of its models'
     * names ([keyInFields]); every role names one of those models (checked on load).
     */
    private fun keyIn(
        provider: StoredProvider,
        stored: String,
    ): Boolean {
        val profile = provider.profile
        val names = provider.models.map { it.id.value }
        return asSent(stored)?.let { keyInFields(it, profile.baseUrl, profile.headers, names) } == true
    }

    companion object {
        @Volatile
        private var instance: Pair<Context, ModelServices>? = null

        /** The process-wide services (one per application object, so tests get fresh ones). */
        fun of(context: Context): ModelServices {
            val app = context.applicationContext
            return instance?.takeIf { it.first === app }?.second
                ?: synchronized(this) {
                    instance?.takeIf { it.first === app }?.second
                        ?: ModelServices(
                            lazy { app.filesDir },
                            lazy { app.noBackupFilesDir },
                            KeystoreCipher(KeystoreCipher.ALIAS),
                            vaultCipher = KeystoreCipher(KeystoreCipher.CHATGPT_ALIAS),
                        ).also {
                            instance = app to it
                        }
                }
        }
    }
}

/** The model settings as the UI shows them. */
internal sealed interface SettingsState {
    /** Not read yet. */
    data object Loading : SettingsState

    /**
     * Usable settings, or none yet ([settings] `null`). [keys] is the status of each provider's
     * stored key; anything but [CredentialStatus.PRESENT] means "enter the key again".
     */
    data class Ready(
        val settings: ModelSettings?,
        val keys: Map<ProviderId, CredentialStatus>,
    ) : SettingsState

    /** Settings that cannot be used: a full-page error with a reset, and nothing deleted. */
    data class Broken(
        val problem: SettingsProblem,
    ) : SettingsState
}

/** What an explicit [ModelServices.reset] did: the [state] it loaded, and what it could not delete. */
internal data class ResetResult(
    val state: SettingsState,
    val left: Set<ResetLeftover>,
)

/** What an explicit reset could not delete. */
internal enum class ResetLeftover {
    /** The settings file: the settings still load as before, keys included. */
    SETTINGS,

    /** Keys no settings use any more: they are never sent, and the next load deletes them. */
    KEYS,
}
