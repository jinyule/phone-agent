package dev.phoneagent.app.model.setup

import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.CredentialStore
import dev.phoneagent.app.model.credential.SealingKeyMissing
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.app.model.settings.mainContextFloor
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProviderProbe
import dev.phoneagent.core.model.openai.WireOptions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID

/**
 * "Test and save" of one provider form (model-layer §4.1). Every model the form names is checked
 * with core's probe of the form's protocol (list the models, then a real trial tool call), main
 * model first: [ProviderProbe] for the OpenAI protocols, each model starting from the request
 * options the previous one passed with, and [AnthropicCheck] for Anthropic Messages, which
 * negotiates nothing and saves no request options. Only when all pass is
 * anything written, in this order: the new key, then the settings (atomically), then the caller
 * is told what was saved so it can prune unused keys and publish the settings. A crash in between
 * may leave keys nobody references, which the next successful load deletes. A check failure
 * writes nothing.
 *
 * The checks can be cancelled at any point and then write nothing. The writes cannot: once begun,
 * they run to the end, so what is on disk and what the caller publishes never disagree, and a
 * cancellation that arrived meanwhile ends the caller's job afterwards (it is not swallowed).
 *
 * The probe sees the typed key through a resolver of its own, which knows only this run's ref:
 * nothing reaches the credential store before the trial passed. Not safe to run concurrently with
 * itself or with a load of the settings: the caller serializes them (ModelServices holds its
 * settings lock over loads, resets and runs), and runs the writes inside a [WriteSection] of its
 * own. ModelServices uses it to keep task key releases and their cleanup from running between
 * write steps.
 */
internal class ModelSetup(
    private val credentials: CredentialStore,
    private val file: ModelSettingsFile,
    private val checks: ProviderChecks,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val newGeneration: () -> String = { UUID.randomUUID().toString() },
) {
    /**
     * Tests [form] and saves it as the only provider, replacing [current] (the loaded settings, or
     * `null`). A blank key keeps the stored key of the same provider when it is readable and the
     * address is on the origin it was saved for ([storedKeyRef]); a typed key is stored under a new
     * ref ending in a whole random UUID, so it does not replace a key an open task may still use.
     * [onModel] is told on [io] which model is being checked; [onSaved] gets the saved settings as
     * the last step of the writes, before anything else can run, cancellation included. The writes
     * of a passed run, [onSaved] among them, run inside [writing]; the checks do not.
     */
    suspend fun testAndSave(
        form: ProviderForm,
        current: ModelSettings?,
        onModel: (ModelId) -> Unit,
        onSaved: (ModelSettings) -> Unit,
        writing: WriteSection,
    ): SetupOutcome {
        val kept = withContext(io) { keptRef(form, current) }
        val typed = form.typedKey.takeIf { form.auth == AuthChoice.API_KEY && it.isNotEmpty() }
        val problems = FormCheck.problems(form, hasStoredKey = kept != null, key = sentKey(typed, kept))
        if (problems.isNotEmpty()) return SetupOutcome.Invalid(problems, FormCheck.compactionFloor(form))
        val ref = typed?.let { SecretRef("api-key/${form.providerId}/${newGeneration()}") } ?: kept
        val credential = ref?.let { Credential.ApiKey(it) } ?: Credential.None
        val profile = form.profile(credential)
        val stored = current?.providers?.firstOrNull { it.profile.id == form.providerId }
        // Making the probe and every trial run on io, closing each reply included (that can still
        // read the socket): the caller may be the main thread, where Android refuses network.
        val run =
            withContext(io) {
                val trialCredentials = TrialCredentials(ref, typed, credentials)
                val trial =
                    if (profile.protocol == ModelProtocol.ANTHROPIC_MESSAGES) {
                        AnthropicTrial(profile, checks.anthropic(trialCredentials))
                    } else {
                        OpenAiTrial(profile, checks.openAi(trialCredentials))
                    }
                try {
                    Trials(form, profile, trial, onModel, stored).run()
                } catch (ignoredUnsendable: IllegalArgumentException) {
                    // The HTTP client refused the address or a header the profile accepted (core checks
                    // both like the client does, so this is a disagreement): a form problem, not a crash.
                    null
                }
            }
        return when (run) {
            null -> {
                SetupOutcome.Invalid(listOf(FormProblem.NOT_SENDABLE))
            }

            is TrialRun.Failed -> {
                SetupOutcome.Failed(run.checks)
            }

            is TrialRun.Passed -> {
                val newKey = typed?.let { checkNotNull(ref) to it }
                withContext(NonCancellable) { writing.run { save(form, profile, run, newKey, onSaved) } }
            }
        }
    }

    /** The ref of the stored key [form] keeps when its key field is blank and the key is readable, or `null`. */
    private fun keptRef(
        form: ProviderForm,
        current: ModelSettings?,
    ): SecretRef? =
        storedKeyRef(form, current)?.takeIf {
            form.typedKey.isEmpty() && credentials.status(it) == CredentialStatus.PRESENT
        }

    /** The key a run sends: [typed], else the stored one [kept] names. */
    private suspend fun sentKey(
        typed: String?,
        kept: SecretRef?,
    ): String? = typed ?: kept?.let { storedKey(it) }

    /**
     * The stored key [ref] names as it is sent ([asSent]), or `null` when it cannot be read: the
     * trial then fails reading it, before it sends anything.
     */
    private suspend fun storedKey(ref: SecretRef): String? =
        try {
            withContext(io) { credentials.secret(Credential.ApiKey(ref), rejected = null) }?.value?.let(::asSent)
        } catch (ignoredUnreadable: ModelError.Auth) {
            // Reported by the trial, which reads it the same way; there is no key to compare.
            null
        }

    /** The writes of a passed [run], as one step that cancellation does not cut short. */
    private suspend fun save(
        form: ProviderForm,
        profile: ProviderProfile,
        run: TrialRun.Passed,
        newKey: Pair<SecretRef, String>?,
        onSaved: (ModelSettings) -> Unit,
    ): SetupOutcome {
        val settings = settingsOf(form, profile, run)
        return withContext(io + NonCancellable) {
            val keyFailure = newKey?.let { (ref, key) -> attempt(SaveFailure.KEY) { credentials.put(ref, key) } }
            when {
                keyFailure != null -> {
                    SetupOutcome.NotSaved(run.checks, keyFailure)
                }

                attempt(SaveFailure.SETTINGS) { file.save(settings) } != null -> {
                    SetupOutcome.NotSaved(run.checks, SaveFailure.SETTINGS)
                }

                else -> {
                    onSaved(settings)
                    SetupOutcome.Saved(settings, run.checks)
                }
            }
        }
    }

    private fun settingsOf(
        form: ProviderForm,
        profile: ProviderProfile,
        run: TrialRun.Passed,
    ): ModelSettings {
        val models =
            run.checks.map {
                StoredModel(
                    it.model,
                    checkNotNull(it.capabilities) { "passed checks have them" },
                    it.windowSource,
                )
            }
        val roles =
            buildMap {
                put(ModelRole.MAIN, RoleBinding(profile.id, ModelId(form.mainModel.trim())))
                form.lightModel.trim().takeIf { it.isNotEmpty() }?.let {
                    put(ModelRole.LIGHT, RoleBinding(profile.id, ModelId(it)))
                }
                form.visionModel.trim().takeIf { it.isNotEmpty() }?.let {
                    put(ModelRole.VISION, RoleBinding(profile.id, ModelId(it)))
                }
            }
        return ModelSettings(providers = listOf(StoredProvider(profile, run.wire, models)), roles = roles)
    }

    /**
     * `null` when [write] finished; else [failure], or [SaveFailure.SEALING_KEY_MISSING] for that
     * Keystore failure. Storage and Keystore failures are reported as an outcome.
     */
    @Suppress("TooGenericExceptionCaught") // Each is named below; any of them means "not saved".
    private inline fun attempt(
        failure: SaveFailure,
        write: () -> Unit,
    ): SaveFailure? =
        try {
            write()
            null
        } catch (ignoredStorage: IOException) {
            // The file system refused the write.
            failure
        } catch (ignoredKeystore: GeneralSecurityException) {
            // The Keystore refused to create or use the key.
            failure
        } catch (ignoredKeyMissing: SealingKeyMissing) {
            // On API 30, the key that sealed the saved keys reads as missing: the user can clear them.
            SaveFailure.SEALING_KEY_MISSING
        } catch (ignoredKeystoreInternal: ProviderException) {
            // Other Keystore-internal failures arrive unchecked.
            failure
        }
}

/**
 * The checks of one form, model by model, with [trial]; stops at the first failure. [stored] is the
 * provider as saved before, whose models' context windows are kept when nothing newer names them.
 */
private class Trials(
    private val form: ProviderForm,
    private val profile: ProviderProfile,
    private val trial: ProtocolTrial,
    private val onModel: (ModelId) -> Unit,
    private val stored: StoredProvider?,
) {
    suspend fun run(): TrialRun {
        val checks = mutableListOf<ModelCheck>()
        for (name in form.models) {
            val model = ModelId(name)
            onModel(model)
            // One floor for every model, whatever its role: a smaller window would not load once the
            // model is the main one. Core fails a listed window below it before the trial.
            when (val report = trial.check(model, initial(name), mainContextFloor(profile, model))) {
                is CheckReport.Failed -> {
                    checks += ModelCheck(model, rolesOf(name), report, null)
                    return TrialRun.Failed(checks)
                }

                is CheckReport.Passed -> {
                    val window = window(name, entryOf(name, report)?.contextTokens)
                    checks +=
                        ModelCheck(model, rolesOf(name), report, listed(name, report, window.tokens), window.source)
                }
            }
        }
        return TrialRun.Passed(checks, trial.wire)
    }

    private fun entryOf(
        name: String,
        passed: CheckReport.Passed,
    ): ListedEntry? = passed.models?.firstOrNull { it.id.value == name }

    /**
     * What the trial starts from: what the protocol knows about the model ([ProtocolTrial.known]),
     * else tools (it calls one); with the form's values.
     */
    private fun initial(name: String): ModelCapabilities {
        val known = trial.known(ModelId(name))
        val vision = known?.vision == true || (name == visionTarget() && form.visionImages)
        val window = window(name, listed = null).tokens
        return known?.copy(vision = vision, contextTokens = window)
            ?: ModelCapabilities(tools = true, vision = vision, contextTokens = window)
    }

    /**
     * The verified capabilities, with what the listing says about the model where the form did
     * not, and what the protocol knows where the listing does not; [window] is the one saved.
     */
    private fun listed(
        name: String,
        passed: CheckReport.Passed,
        window: Int,
    ): ModelCapabilities {
        val said = entryOf(name, passed)?.vision ?: trial.known(ModelId(name))?.vision
        val vision = if (name == visionTarget()) form.visionImages || said == true else said ?: false
        return passed.capabilities.copy(vision = vision, contextTokens = window)
    }

    /**
     * The context window saved for [name] and where it came from (the rule of
     * [ProviderForm.contextTokens]): the form's value for the main model (checked against the floor
     * by [FormCheck]; [typedSource]), else the first of the provider's [listed] value (a smaller one
     * has already failed the check: [ShortWindow]), the one the protocol knows and the stored one,
     * with its stored source, that is at least the floor, else the default. The floor is the main
     * model's ([mainContextFloor]) for every model: a smaller window would not load once [name] is
     * the main model ([dev.phoneagent.app.model.settings.SettingsProblemKind.MAIN_CONTEXT_TOO_SMALL]).
     */
    private fun window(
        name: String,
        listed: Int?,
    ): Window {
        val floor = mainContextFloor(profile, ModelId(name))
        val saved = storedModel(name)
        val typed = form.contextTokens.takeIf { name == form.mainModel.trim() }
        if (typed != null) return Window(typed, typedSource(typed, saved))
        return listOfNotNull(
            listed?.let { Window(it, WindowSource.LISTING) },
            trial.known(ModelId(name))?.contextTokens?.let { Window(it, WindowSource.KNOWN_MODEL) },
            saved?.let { Window(it.capabilities.contextTokens, it.windowSource) },
        ).firstOrNull { it.tokens >= floor } ?: Window(ProviderForm.DEFAULT_CONTEXT_TOKENS, WindowSource.DEFAULT)
    }

    /**
     * Where a window [typed] into the form came from: the source of [saved]'s window when it is the
     * same window ([ProviderForm.of] starts the form with it), else the form. A saved default is
     * never put into the form, so the same number there is the user's.
     */
    private fun typedSource(
        typed: Int,
        saved: StoredModel?,
    ): WindowSource =
        saved
            ?.takeIf { it.capabilities.contextTokens == typed && it.windowSource != WindowSource.DEFAULT }
            ?.windowSource ?: WindowSource.FORM

    private fun storedModel(name: String): StoredModel? = stored?.models?.firstOrNull { it.id.value == name }

    private fun visionTarget(): String = form.visionModel.trim().ifEmpty { form.mainModel.trim() }

    private fun rolesOf(name: String): Set<ModelRole> =
        buildSet {
            if (form.mainModel.trim() == name) add(ModelRole.MAIN)
            if (form.lightModel.trim() == name) add(ModelRole.LIGHT)
            if (form.visionModel.trim() == name) add(ModelRole.VISION)
        }
}

/** A context window to save, and where it came from (`null`: a stored one saved before sources were kept). */
private data class Window(
    val tokens: Int,
    val source: WindowSource?,
)

private sealed interface TrialRun {
    val checks: List<ModelCheck>

    class Failed(
        override val checks: List<ModelCheck>,
    ) : TrialRun

    class Passed(
        override val checks: List<ModelCheck>,
        val wire: WireOptions?,
    ) : TrialRun
}

/** One protocol's check of a model, and what a passed run of them saves. */
private interface ProtocolTrial {
    /** The request options to save after the checks so far passed; `null` for a protocol that saves none. */
    val wire: WireOptions?

    /** What the protocol knows about [model] before any check (its preset's capabilities), or `null`. */
    fun known(model: ModelId): ModelCapabilities?

    /**
     * Checks [model], starting from [capabilities]; a listed window below [floor] fails it at the
     * listing, before the trial ([ShortWindow]).
     */
    suspend fun check(
        model: ModelId,
        capabilities: ModelCapabilities,
        floor: Long,
    ): CheckReport
}

/** The OpenAI protocols: each model starts from the request options the previous one passed with. */
private class OpenAiTrial(
    private val profile: ProviderProfile,
    private val probe: ProviderProbe,
) : ProtocolTrial {
    override var wire: WireOptions = WireOptions.defaultsFor(profile)
        private set

    override fun known(model: ModelId): ModelCapabilities? = null

    override suspend fun check(
        model: ModelId,
        capabilities: ModelCapabilities,
        floor: Long,
    ): CheckReport =
        when (val result = probe.testAndSave(profile, model, capabilities, wire = wire, contextFloor = floor)) {
            is ProbeResult.Failed -> {
                CheckReport.of(result)
            }

            is ProbeResult.Passed -> {
                wire = result.wire
                CheckReport.of(result)
            }
        }
}

/**
 * Anthropic Messages: the recommended settings of the endpoint and model
 * ([dev.phoneagent.core.model.anthropic.AnthropicSettings.defaultsFor]), nothing negotiated, and
 * nothing but the models saved. The preset's models start from its capabilities on any endpoint.
 */
private class AnthropicTrial(
    private val profile: ProviderProfile,
    private val probe: AnthropicCheck,
) : ProtocolTrial {
    override val wire: WireOptions? get() = null

    override fun known(model: ModelId): ModelCapabilities? = AnthropicPresets.capabilities(model)

    override suspend fun check(
        model: ModelId,
        capabilities: ModelCapabilities,
        floor: Long,
    ): CheckReport = CheckReport.of(probe.testAndSave(profile, model, capabilities, floor))
}

/**
 * The key of a "test and save" run: [typed] under [ref] (never stored before the run passed), or
 * the stored key under [ref] when nothing was typed. Any other ref is not this run's.
 */
private class TrialCredentials(
    private val ref: SecretRef?,
    private val typed: String?,
    private val stored: CredentialResolver,
) : CredentialResolver {
    override suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue? =
        when {
            credential == Credential.None -> null

            credential !is Credential.ApiKey || credential.secretRef != ref -> throw ModelError.Auth(
                "not this check's key",
            )

            typed != null -> SecretValue(typed)

            else -> stored.secret(credential, rejected)
        }

    /** Nothing to do: a trial hands out API keys only, and those are never refused for good. */
    override suspend fun refused(
        credential: Credential,
        value: SecretValue,
    ) = Unit
}

/**
 * One model's "test and save".
 *
 * @property model the model.
 * @property roles the roles the form gives it.
 * @property result what core's probe found.
 * @property capabilities what is saved for it when it passed, else `null`.
 * @property windowSource where the context window of [capabilities] came from, saved with it.
 */
internal data class ModelCheck(
    val model: ModelId,
    val roles: Set<ModelRole>,
    val result: CheckReport,
    val capabilities: ModelCapabilities?,
    val windowSource: WindowSource? = null,
)

/** What a "test and save" did. */
internal sealed interface SetupOutcome {
    /**
     * The loaded settings file is broken (ModelServices does not run [ModelSetup] then): nothing was
     * sent, written or deleted. Only an explicit reset, which deletes the file and every key, makes
     * saving possible again.
     */
    data object SettingsBroken : SetupOutcome

    /**
     * The form cannot be tested; nothing was sent or written. [contextFloor] is the smallest
     * context window the main model takes when [problems] holds
     * [FormProblem.CONTEXT_BELOW_COMPACTION] (its text names the threshold one below), else `null`.
     */
    data class Invalid(
        val problems: List<FormProblem>,
        val contextFloor: Long? = null,
    ) : SetupOutcome

    /** A model failed its check (the last of [checks]); nothing was written. */
    data class Failed(
        val checks: List<ModelCheck>,
    ) : SetupOutcome

    /** Every model passed but writing failed at [what]; the previous settings stay in effect. */
    data class NotSaved(
        val checks: List<ModelCheck>,
        val what: SaveFailure,
    ) : SetupOutcome

    /** Every model passed and [settings] are saved. */
    data class Saved(
        val settings: ModelSettings,
        val checks: List<ModelCheck>,
    ) : SetupOutcome
}

/** Which write of a passed "test and save" failed. */
internal enum class SaveFailure {
    /** Storing the key (Keystore or file), for any reason but [SEALING_KEY_MISSING]. */
    KEY,

    /**
     * Storing the key, on API 30: the Keystore key that sealed the saved keys reads as missing
     * ([SealingKeyMissing]). It may only have failed to be reached, and a later save may go
     * through; if it is gone for good, only clearing the saved keys (`ModelServices.clearKeys`)
     * lets a save make a new one.
     */
    SEALING_KEY_MISSING,

    /** Writing the settings file. */
    SETTINGS,
}

/** Where a passed save's writes run: [run] calls `writes` once and returns what it returns. */
internal fun interface WriteSection {
    suspend fun run(writes: suspend () -> SetupOutcome): SetupOutcome
}
