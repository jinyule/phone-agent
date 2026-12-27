package dev.phoneagent.app.model.setup

import dev.phoneagent.app.model.chatgpt.ChatGptSignIns
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.app.model.settings.mainContextFloor
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProviderPresets
import dev.phoneagent.core.model.openai.ProviderProbe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * "Test and save" of a ChatGPT plan's model: as [ModelSetup] does for a form, but the credential is
 * a sign-in that is already kept ([ChatGptSignIns]), the address is the plan's fixed one, and only a
 * model of the signed-in account's own list passes ([ProviderProbe.testAndSave]).
 *
 * The sign-in must be good before anything is sent, and again before anything is written: a token's
 * renewal may have failed for good meanwhile. The caller holds the settings lock over a whole run,
 * and a sign-out or a deletion waits for that lock, so neither can come between that last look and
 * the write. Signing in again does not wait for it (the user is in the browser meanwhile): a run it
 * came into is refused by the count of sign-ins ([ChatGptSignIns.signInsOf]), as it checked the
 * model with what the sign-in allowed before.
 */
internal class PlanSetup(
    private val signIns: ChatGptSignIns,
    private val credentials: CredentialResolver,
    private val file: ModelSettingsFile,
    private val checks: ProviderChecks,
    private val io: CoroutineDispatcher,
) {
    /** The models the plan of the sign-in [ref] offers. Asks ChatGPT; changes nothing. */
    suspend fun models(ref: SecretRef): PlanModels =
        withContext(io) {
            try {
                val listed = probe(ref).listModels(profileOf(ref)).orEmpty()
                PlanModels.Listed(listed.map { PlanModel(it.id, it.displayName ?: it.id.value, it.vision) })
            } catch (failed: ModelError) {
                PlanModels.Failed(failed.kind)
            }
        }

    /**
     * Tests [choice] and saves it as the only provider, replacing whatever was saved. [onSaved] gets
     * the saved settings as the last step of the writes, which run inside [writing] to their end
     * once begun, as [ModelSetup.testAndSave]'s do. A run cancelled before writes nothing.
     */
    suspend fun testAndSave(
        choice: PlanChoice,
        onSaved: (ModelSettings) -> Unit,
        writing: suspend (suspend () -> PlanOutcome) -> PlanOutcome,
    ): PlanOutcome {
        val before = signIns.signInsOf(choice.ref)
        val access = signIns.access(choice.ref)
        if (access != PlanAccess.READY) return PlanOutcome.NotSignedIn(access)
        val profile = profileOf(choice.ref)
        val floor = mainContextFloor(profile, choice.model)
        val start =
            ModelCapabilities(
                tools = true,
                vision = choice.readsImages,
                contextTokens = ProviderForm.DEFAULT_CONTEXT_TOKENS,
            )
        val result =
            withContext(io) { probe(choice.ref).testAndSave(profile, choice.model, start, contextFloor = floor) }
        return when (result) {
            is ProbeResult.Failed -> {
                PlanOutcome.Failed(CheckReport.of(result))
            }

            is ProbeResult.Passed -> {
                val settings = settingsOf(choice, profile, result)
                withContext(NonCancellable) { writing { saved(choice.ref, before, settings, onSaved) } }
            }
        }
    }

    private suspend fun saved(
        ref: SecretRef,
        before: Int,
        settings: ModelSettings,
        onSaved: (ModelSettings) -> Unit,
    ): PlanOutcome {
        val access = signIns.access(ref)
        return when {
            access != PlanAccess.READY -> PlanOutcome.NotSignedIn(access)
            signIns.signInsOf(ref) != before -> PlanOutcome.SignInChanged
            else -> withContext(io) { written(settings, onSaved) }
        }
    }

    private fun written(
        settings: ModelSettings,
        onSaved: (ModelSettings) -> Unit,
    ): PlanOutcome {
        try {
            file.save(settings)
        } catch (ignoredStorage: IOException) {
            // The file system refused the write; the old settings stay.
            return PlanOutcome.NotSaved
        }
        onSaved(settings)
        return PlanOutcome.Saved(settings)
    }

    private fun probe(ref: SecretRef): ProviderProbe = checks.openAi(OneSignIn(ref, credentials))

    private fun profileOf(ref: SecretRef): ProviderProfile =
        ProviderPresets.CHATGPT.profile(ProviderId(ProviderPresets.CHATGPT.id), Credential.ChatGptPlan(ref))

    /** The list says what the account may use; what it does not say comes from [choice] and the default. */
    private fun settingsOf(
        choice: PlanChoice,
        profile: ProviderProfile,
        passed: ProbeResult.Passed,
    ): ModelSettings {
        val listed = passed.models?.firstOrNull { it.id == choice.model }
        val window = listed?.contextTokens
        val capabilities =
            passed.capabilities.copy(
                vision = choice.readsImages || listed?.vision == true,
                contextTokens = window ?: ProviderForm.DEFAULT_CONTEXT_TOKENS,
            )
        val source = if (window == null) WindowSource.DEFAULT else WindowSource.LISTING
        val provider = StoredProvider(profile, passed.wire, listOf(StoredModel(choice.model, capabilities, source)))
        return ModelSettings(
            providers = listOf(provider),
            roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, choice.model)),
        )
    }
}

/** The token of the sign-in [ref] and nothing else, from [stored]. */
private class OneSignIn(
    private val ref: SecretRef,
    private val stored: CredentialResolver,
) : CredentialResolver {
    override suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue? {
        if (credential != Credential.ChatGptPlan(ref)) throw ModelError.Auth("not this check's sign-in")
        return stored.secret(credential, rejected)
    }

    override suspend fun refused(
        credential: Credential,
        value: SecretValue,
    ) {
        if (credential == Credential.ChatGptPlan(ref)) stored.refused(credential, value)
    }
}

/**
 * A ChatGPT plan's model to test and save as the main model of every role.
 *
 * @property ref the sign-in.
 * @property model the model, one the plan lists ([PlanSetup.models]).
 * @property readsImages whether to give it screenshots.
 */
internal data class PlanChoice(
    val ref: SecretRef,
    val model: ModelId,
    val readsImages: Boolean,
)

/** What [PlanSetup.models] found. */
internal sealed interface PlanModels {
    /** The plan's [models], in ChatGPT's order. */
    data class Listed(
        val models: List<PlanModel>,
    ) : PlanModels

    /** ChatGPT gave no list, for [kind]. */
    data class Failed(
        val kind: ModelErrorKind,
    ) : PlanModels
}

/**
 * A model of a ChatGPT plan.
 *
 * @property id the name requests use.
 * @property name the name to show.
 * @property readsImages whether it reads images, `null` when ChatGPT does not say.
 */
internal data class PlanModel(
    val id: ModelId,
    val name: String,
    val readsImages: Boolean? = null,
)

/** What [PlanSetup.testAndSave] did. Only [Saved] changed anything. */
internal sealed interface PlanOutcome {
    /** The loaded settings file is broken: nothing was sent. Only an explicit reset makes saving possible. */
    data object SettingsBroken : PlanOutcome

    /** No request can go out with the sign-in now, or no longer could once the model passed. */
    data class NotSignedIn(
        val access: PlanAccess,
    ) : PlanOutcome

    /** The user signed in again while the model was tested: it has to be tested again. */
    data object SignInChanged : PlanOutcome

    /** The model failed its check. */
    data class Failed(
        val report: CheckReport.Failed,
    ) : PlanOutcome

    /** The model passed, but the settings could not be written; the previous ones stay in effect. */
    data object NotSaved : PlanOutcome

    /** The model passed and [settings] are saved. */
    data class Saved(
        val settings: ModelSettings,
    ) : PlanOutcome
}
