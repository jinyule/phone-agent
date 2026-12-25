package dev.phoneagent.app.model

import android.content.Context
import androidx.annotation.VisibleForTesting
import dev.phoneagent.app.model.chatgpt.AppCredentials
import dev.phoneagent.app.model.chatgpt.ChatGptBuilder
import dev.phoneagent.app.model.chatgpt.ChatGptSignIns
import dev.phoneagent.app.model.chatgpt.SignInRemoved
import dev.phoneagent.app.model.chatgpt.SignOutEnd
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.CredentialStore
import dev.phoneagent.app.model.credential.KeystoreCipher
import dev.phoneagent.app.model.credential.SecretCipher
import dev.phoneagent.app.model.credential.chatGptVaultDir
import dev.phoneagent.app.model.credential.credentialsDir
import dev.phoneagent.app.model.credential.storedKeysIn
import dev.phoneagent.app.model.credential.storedRecordsIn
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsLoad
import dev.phoneagent.app.model.settings.SettingsProblem
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.app.model.settings.providerAt
import dev.phoneagent.app.model.setup.ModelSetup
import dev.phoneagent.app.model.setup.PlanChoice
import dev.phoneagent.app.model.setup.PlanModels
import dev.phoneagent.app.model.setup.PlanOutcome
import dev.phoneagent.app.model.setup.PlanSetup
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.setup.WriteSection
import dev.phoneagent.app.model.setup.asSent
import dev.phoneagent.app.model.setup.keyInFields
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
 * there (the vault), sealed by `vaultCipher` (in the app, under a Keystore key of their own),
 * which nothing here deletes. Keys neither the settings nor an open task references are deleted
 * only with usable settings: while the file is broken, nothing is saved or deleted until an
 * explicit [reset]. [clearKeys] deletes every key whatever the settings, only when asked.
 * Settings in which a provider's readable key is part of its address, a header or a model name
 * ([keyInFields], as "test and save" checks a form) are broken too
 * ([SettingsProblemKind.KEY_IN_SETTINGS]): written before that check, or by hand, they would send
 * and show the key. A key that cannot be read is not compared; it is only asked for again.
 *
 * Two locks, always taken in this order. [reload], [reset], [clearKeys], [testAndSave],
 * [testAndSavePlan] and [endSignIn] hold the outer [lock] from start to end, a save's provider
 * checks included: the UI and the debug injection cannot interleave them, and neither the settings
 * nor whether the user is signed in to ChatGPT changes while a save checks. A task takes its
 * snapshot under it too, so a task opening while a save checks waits for the save and gets what it
 * saved. The inner keys lock guards what is on disk against the holds of open tasks: every load and
 * publish, a save's writes (new key, settings, publish, deleting keys nobody uses), a reset,
 * clearing the keys, taking a snapshot with its hold and giving a hold back. Giving one back takes
 * only the inner lock, so a task closes without waiting for a save's checks; nothing waits for
 * another lock while holding the inner one. A save publishes its settings as part of its writes
 * ([ModelSetup]), so cancelling it never leaves [state] behind what is on disk.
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
    chatGpt: ChatGptBuilder = ChatGptBuilder.OPENAI,
    adaptersOn: (CredentialResolver) -> ModelAdapters = ::ModelAdapters,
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

    /** The API keys only; requests get their credentials through [adapters]. */
    val credentials: CredentialStore = CredentialStore(lazy { credentialsDir(noBackupDir.value) }, cipher, io)

    /**
     * The ChatGPT sign-in records, apart from the keys. For [chatGptSignIns] alone: a record read
     * from here holds the sign-in's tokens.
     */
    private val chatGptVault: ChatGptVaultFiles =
        ChatGptVaultFiles(lazy { chatGptVaultDir(noBackupDir.value) }, vaultCipher)

    /** The ChatGPT sign-ins. Only classes the app's class boundaries name may use them. */
    val chatGptSignIns: ChatGptSignIns = ChatGptSignIns(chatGptVault, noBackupDir, io, chatGpt)

    private val file = ModelSettingsFile(lazy { File(filesDir.value, ModelSettingsFile.NAME) })
    private val setup = ModelSetup(credentials, file, checks, io)
    private val current = MutableStateFlow<SettingsState>(SettingsState.Loading)
    private val taskKeys = mutableSetOf<TaskKey>()
    private val keysLock = Mutex()

    /** The settings as last loaded or saved. */
    val state: StateFlow<SettingsState> = current.asStateFlow()

    private val resolver = AppCredentials(credentials, chatGptSignIns)

    /** The adapters tasks use: their requests get each credential from the store of its kind ([AppCredentials]). */
    val adapters: ModelAdapters by lazy { adaptersOn(resolver) }

    private val plans = PlanSetup(chatGptSignIns, resolver, file, checks, io)

    /** The models the plan of a ChatGPT sign-in offers ([PlanSetup.models]); waits for no save. */
    val planModels: suspend (SecretRef) -> PlanModels = plans::models

    /** Reads the settings again, and on success deletes keys neither they nor open tasks use. */
    suspend fun reload(): SettingsState = lock.withLock { keysLock.withLock { load() } }

    private suspend fun load(): SettingsState =
        withContext(io) {
            publish(credentials.read(file))
        }

    private fun publish(next: SettingsState): SettingsState {
        if (next is SettingsState.Ready) retainKeys(next.settings)
        current.value = next
        return next
    }

    /**
     * The snapshot for a new task and a hold on its readable API key, if it uses one; waits for a
     * save, reload or reset under way. The caller releases the hold if opening fails, or when the
     * task can no longer be resumed.
     */
    suspend fun takeTaskSettings(): TaskModelSettings? =
        lock.withLock {
            keysLock.withLock {
                val ready = (current.value.takeUnless { it == SettingsState.Loading } ?: load()) as? SettingsState.Ready
                val settings = ready?.settings ?: return@withLock null
                val provider = settings.binding(ModelRole.MAIN).provider
                val apiKey =
                    settings.providers
                        .first { it.profile.id == provider }
                        .profile.credential as? Credential.ApiKey
                val missing = apiKey != null && ready.keys[provider] != CredentialStatus.PRESENT
                val held = apiKey?.takeUnless { missing }?.let { TaskKey(it.secretRef).also(taskKeys::add) }
                TaskModelSettings(settings, missing, held)
            }
        }

    /** The saved settings and the key (if any) reserved for their main model. */
    data class TaskModelSettings(
        val settings: ModelSettings,
        val keyMissing: Boolean,
        val key: TaskKey?,
    )

    /** One task's hold on [ref]. Taking it never copies the key itself. */
    inner class TaskKey(
        val ref: SecretRef,
    ) {
        /**
         * Gives up this hold once, including when the task's start was cancelled, and deletes keys
         * nobody uses any more. Waits only for disk work on the keys (a load, a save's writes, a
         * reset), never for a save's provider checks.
         */
        suspend fun release() {
            withContext(NonCancellable) {
                keysLock.withLock {
                    if (!taskKeys.remove(this@TaskKey)) return@withLock
                    val ready = current.value as? SettingsState.Ready ?: return@withLock
                    withContext(io) { retainKeys(ready.settings) }
                }
            }
        }
    }

    private fun retainKeys(settings: ModelSettings?) {
        credentials.retainOnly(settings?.refs().orEmpty() + taskKeys.map { it.ref })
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
            val now = keysLock.withLock { current.value.takeUnless { it == SettingsState.Loading } ?: load() }
            if (now is SettingsState.Broken) return@withLock SetupOutcome.SettingsBroken
            setup.testAndSave(
                form,
                (now as? SettingsState.Ready)?.settings,
                onModel,
                onSaved = { saved -> publish(credentials.ready(saved)) },
                writing = WriteSection { writes -> keysLock.withLock { writes() } },
            )
        }

    /**
     * "Test and save" of a ChatGPT plan's model ([PlanSetup.testAndSave]), as [testAndSave] does for
     * a form: it replaces the saved provider, whose key is deleted once no open task uses it.
     */
    suspend fun testAndSavePlan(choice: PlanChoice): PlanOutcome =
        lock.withLock {
            val now = keysLock.withLock { current.value.takeUnless { it == SettingsState.Loading } ?: load() }
            if (now is SettingsState.Broken) return@withLock PlanOutcome.SettingsBroken
            plans.testAndSave(
                choice,
                onSaved = { saved -> publish(credentials.ready(saved)) },
                writing = { writes -> keysLock.withLock { writes() } },
            )
        }

    /**
     * Signs out of the ChatGPT sign-in [ref], once a save under way is over: a save tests with the
     * sign-in and must find it as it was. With [delete], its record is deleted too, and before that
     * the settings that use it, so that none names a sign-in that is gone; when those cannot be
     * written, nothing is done ([SignInEnded.SettingsKept]). Broken settings name none and stay.
     * Tasks using it are the caller's to stop first.
     */
    suspend fun endSignIn(
        ref: SecretRef,
        delete: Boolean = false,
    ): SignInEnded =
        lock.withLock {
            when {
                !delete -> SignInEnded.SignedOut(chatGptSignIns.signOut(ref))
                keysLock.withLock { forgotten(ref) } -> SignInEnded.Deleted(chatGptSignIns.delete(ref))
                else -> SignInEnded.SettingsKept
            }
        }

    /** The settings use the sign-in [ref] no more; `false` when they still do, as writing them failed. */
    private suspend fun forgotten(ref: SecretRef): Boolean {
        val now = current.value.takeUnless { it == SettingsState.Loading } ?: load()
        val settings = (now as? SettingsState.Ready)?.settings
        val left = settings?.without(ref)
        if (settings == left) return true
        return withContext(io + NonCancellable) {
            (if (left == null) deleted(file) else saved(file, left)).also { publish(credentials.read(file)) }
        }
    }

    /**
     * Deletes the settings and every key, including ones held by open tasks: the only way out of
     * broken settings. A settings file that could not be deleted loads as before, its keys kept.
     * [ResetResult.left] reports what remains; the next load retries unused keys. ChatGPT sign-ins
     * stay.
     */
    suspend fun reset(): ResetResult =
        lock.withLock {
            keysLock.withLock {
                withContext(io + NonCancellable) {
                    val settingsGone = deleted(file)
                    if (settingsGone) taskKeys.clear()
                    val next = credentials.read(file)
                    val keysGone =
                        next !is SettingsState.Ready || credentials.retainOnly(next.settings?.refs().orEmpty())
                    current.value = next
                    ResetResult(
                        next,
                        setOfNotNull(
                            ResetLeftover.SETTINGS.takeUnless { settingsGone },
                            ResetLeftover.KEYS.takeUnless { keysGone },
                        ),
                    )
                }
            }
        }

    /**
     * Deletes every saved API key, including ones held by open tasks, whose holds go with them; the
     * settings, the ChatGPT sign-ins and the Keystore key stay. The settings then load with each key
     * [CredentialStatus.MISSING], to be entered again. The way out on API 30 when a key entered again
     * is not stored because the Keystore key that sealed the saved ones reads as missing
     * ([dev.phoneagent.app.model.credential.SealingKeyMissing]): with no key saved, the next save
     * makes a new Keystore key. [ResetResult.left] has [ResetLeftover.KEYS] when a key could not be
     * deleted, or the keys not even listed.
     */
    suspend fun clearKeys(): ResetResult =
        lock.withLock {
            keysLock.withLock {
                withContext(io + NonCancellable) {
                    taskKeys.clear()
                    val keysGone = credentials.retainOnly(emptySet())
                    val next = credentials.read(file)
                    current.value = next
                    ResetResult(next, setOfNotNull(ResetLeftover.KEYS.takeUnless { keysGone }))
                }
            }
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
                        ?: appServices(app).also {
                            instance = app to it
                        }
                }
        }

        /**
         * Makes [services] the services of [context]'s application, before anything was given its own:
         * the sign-ins and the tasks keep the ones they were made with, which may reach the real servers.
         *
         * @throws IllegalStateException when [of] already gave some; the caller then runs in a process
         *   of its own.
         */
        @VisibleForTesting
        fun install(
            context: Context,
            services: ModelServices,
        ) {
            val app = context.applicationContext
            synchronized(this) {
                check(instance?.first !== app) { "other model services are in use already: run this alone" }
                instance = app to services
            }
        }
    }
}

/** The settings in [file] as [ready] shows them. */
private fun CredentialStore.read(file: ModelSettingsFile): SettingsState =
    when (val load = file.load()) {
        SettingsLoad.Empty -> ready(null)
        is SettingsLoad.Loaded -> ready(load.settings)
        is SettingsLoad.Broken -> SettingsState.Broken(load.problem)
    }

/**
 * [settings] as loaded or saved, with each stored key's status; [SettingsProblemKind.KEY_IN_SETTINGS]
 * when a key is part of its provider's other fields ([keyInFields]). Each key is decrypted once
 * for both: one that cannot be read now is not compared, and is not shown usable either, so a
 * later load reads it again and compares it before it is.
 */
private fun CredentialStore.ready(settings: ModelSettings?): SettingsState {
    val keys = LinkedHashMap<ProviderId, CredentialStatus>()
    for ((index, provider) in settings?.providers.orEmpty().withIndex()) {
        val ref = (provider.profile.credential as? Credential.ApiKey)?.secretRef ?: continue
        val (status, leaking) = statusAnd(ref) { stored -> keyIn(provider, stored) }
        if (leaking) {
            return SettingsState.Broken(SettingsProblem(SettingsProblemKind.KEY_IN_SETTINGS, providerAt(index)))
        }
        keys[provider.profile.id] = status
    }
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

/** Whether [settings] are in [file] now; when they cannot be written, it stays as it was. */
private fun saved(
    file: ModelSettingsFile,
    settings: ModelSettings,
): Boolean {
    try {
        file.save(settings)
    } catch (ignoredUnwritable: IOException) {
        // The old settings stay; the caller says so.
        return false
    }
    return true
}

/** What [ModelServices.endSignIn] did. */
internal sealed interface SignInEnded {
    /** The user is signed out, as [end] says; the settings stay. */
    data class SignedOut(
        val end: SignOutEnd,
    ) : SignInEnded

    /** The settings use the sign-in no more, and it is [removed]. */
    data class Deleted(
        val removed: SignInRemoved,
    ) : SignInEnded

    /** Nothing was done: the settings that use the sign-in could not be written. */
    data object SettingsKept : SignInEnded
}

/**
 * The services in [app]'s directories, each Keystore key told where the records sealed with it are
 * ([KeystoreCipher.sealedRecords]). Device tests have [chatGpt], [checks] and [adaptersOn] reach local servers.
 */
internal fun appServices(
    app: Context,
    chatGpt: ChatGptBuilder = ChatGptBuilder.OPENAI,
    checks: ProviderChecks = ProviderChecks(),
    adaptersOn: (CredentialResolver) -> ModelAdapters = ::ModelAdapters,
): ModelServices {
    val noBackupDir = lazy { app.noBackupFilesDir }
    return ModelServices(
        lazy { app.filesDir },
        noBackupDir,
        KeystoreCipher(KeystoreCipher.ALIAS) { storedKeysIn(credentialsDir(noBackupDir.value)) },
        checks,
        vaultCipher =
            KeystoreCipher(
                KeystoreCipher.CHATGPT_ALIAS,
            ) { storedRecordsIn(chatGptVaultDir(noBackupDir.value)) },
        chatGpt = chatGpt,
        adaptersOn = adaptersOn,
    )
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

/**
 * What an explicit [ModelServices.reset] or [ModelServices.clearKeys] did: the [state] it loaded, and
 * what it could not delete.
 */
internal data class ResetResult(
    val state: SettingsState,
    val left: Set<ResetLeftover>,
)

/** What an explicit reset could not delete. */
internal enum class ResetLeftover {
    /** The settings file: the settings still load as before, keys included. */
    SETTINGS,

    /**
     * Keys: after a reset, ones no settings use any more, never sent, which the next load deletes;
     * after clearing the keys, also ones the settings still name, until a later clear.
     */
    KEYS,
}
