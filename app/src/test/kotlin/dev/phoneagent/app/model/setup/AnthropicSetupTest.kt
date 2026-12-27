package dev.phoneagent.app.model.setup

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.app.ui.settings.StepState
import dev.phoneagent.app.ui.settings.stepsOf
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.anthropic.AnthropicListedModel
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicProbeStep
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.model.anthropic.AnthropicWindowBelowFloor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/**
 * "Test and save" of Anthropic Messages providers: core's probe against a loopback gateway, and a
 * stand-in for the Claude API, which tests cannot reach.
 */
@RunWith(AndroidJUnit4::class)
class AnthropicSetupTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeAnthropicProvider()
    private val cipher = SoftwareCipher()
    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val services by lazy { ModelServices(files, noBackup, cipher) }
    private val settingsFile get() = File(files, ModelSettingsFile.NAME)
    private val keyFiles get() = File(noBackup, "credentials").listFiles().orEmpty().toList()

    /** A custom form for the gateway, with a main and a light model. */
    private val gateway get() =
        ProviderForm
            .start(null)
            .copy(
                baseUrl = provider.baseUrl,
                protocol = ModelProtocol.ANTHROPIC_MESSAGES,
                apiKey = KEY,
                mainModel = "gateway-main",
                lightModel = "gateway-light",
            )

    @After
    fun stop() {
        provider.close()
    }

    private fun save(
        form: ProviderForm,
        on: ModelServices = services,
    ): SetupOutcome =
        runBlocking {
            on.reload()
            on.testAndSave(form)
        }

    private fun SetupOutcome.Saved.credential(): Credential =
        settings.providers
            .single()
            .profile.credential

    @Test
    fun aKeyInAModelNameTheAddressOrAHeaderIsInvalidBeforeAnyRequestOnEitherProtocol() {
        val checked = mutableListOf<ModelId>()

        fun outcome(form: ProviderForm) =
            runBlocking {
                services.reload()
                services.testAndSave(form) { checked += it }
            }
        val forms =
            listOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.ANTHROPIC_MESSAGES)
                .flatMap { protocol ->
                    val form =
                        gateway.copy(
                            protocol = protocol,
                            visionModel = "gateway-vision",
                            visionImages = true,
                            headers = mapOf("X-Team" to "phone"),
                        )
                    listOf(
                        "main" to form.copy(mainModel = "model-$KEY"),
                        "light" to form.copy(lightModel = KEY),
                        "vision" to form.copy(visionModel = "$KEY-vision"),
                        "address" to form.copy(baseUrl = "${provider.baseUrl}/$KEY"),
                        "header name" to form.copy(headers = mapOf("X-$KEY" to "phone")),
                        "header value" to form.copy(headers = mapOf("X-Team" to "team-$KEY")),
                    ).map { (field, it) -> "$protocol $field" to it }
                }.toMap()
        val refused = forms.mapValues { (_, it) -> (outcome(it) as? SetupOutcome.Invalid)?.problems }
        assertEquals(
            forms.mapValues { true },
            refused.mapValues { FormProblem.KEY_IN_OTHER_FIELD in it.value.orEmpty() },
        )
        assertEquals(listOf(0, 0), listOf(provider.requests.size, checked.size))
        assertNothingWritten()

        save(gateway) as SetupOutcome.Saved
        val sent = provider.requests.size
        val before = settingsFile.readText()
        // The stored key, kept by a blank key field: the address and a header are only the app's to check.
        val keeping = gateway.copy(apiKey = "")
        val kept =
            listOf(
                keeping.copy(mainModel = "model-$KEY"),
                keeping.copy(baseUrl = "${provider.baseUrl}/$KEY"),
                keeping.copy(headers = mapOf("X-Team" to "team-$KEY")),
            ).map(::outcome)
        assertEquals(List(3) { SetupOutcome.Invalid(listOf(FormProblem.KEY_IN_OTHER_FIELD)) }, kept)
        assertEquals(listOf(sent, 0), listOf(provider.requests.size, checked.size))
        assertEquals(before, settingsFile.readText())
    }

    @Test
    fun aKeyInTheShapeTheAddressOrAHeaderNameTakesOnTheWireIsInvalidBeforeAnyRequest() {
        val checked = mutableListOf<ModelId>()

        fun outcome(form: ProviderForm) =
            runBlocking {
                services.reload()
                services.testAndSave(form) { checked += it }
            }
        val lower = gateway.copy(apiKey = "pa-test-not-real")
        val forms =
            mapOf(
                "host in capitals" to lower.copy(baseUrl = "https://PA-TEST-NOT-REAL.example.invalid"),
                "escaped letter" to lower.copy(baseUrl = "${provider.baseUrl}/%70a-test-not-real"),
                "header name in capitals" to lower.copy(headers = mapOf("X-PA-TEST-NOT-REAL" to "1")),
                "escaped first letter" to gateway.copy(baseUrl = "${provider.baseUrl}/%73k-test-not-a-real-key"),
                "escaped dash" to gateway.copy(baseUrl = "${provider.baseUrl}/sk%2Dtest-not-a-real-key"),
            )
        val seen = forms.mapValues { (_, it) -> outcome(it) }
        assertEquals(forms.mapValues { SetupOutcome.Invalid(listOf(FormProblem.KEY_IN_OTHER_FIELD)) }, seen)
        assertEquals(listOf(0, 0), listOf(provider.requests.size, checked.size))
        assertNothingWritten()
    }

    @Test
    fun aStoredKeyIsComparedAsItIsSentWithoutTheBlanksAroundIt() {
        val ref = SecretRef("api-key/custom/padded")
        val kept = gateway.copy(apiKey = "", lightModel = "")
        val stored = kept.profile(Credential.ApiKey(ref))
        val main = ModelId("gateway-main")
        val existing =
            SettingsFixtures.anthropic(
                profile = stored,
                models = listOf(StoredModel(main, SettingsFixtures.verified.copy(contextTokens = 200_000))),
                roles = mapOf(ModelRole.MAIN to RoleBinding(stored.id, main)),
            )
        services.credentials.put(ref, " pa-test-not-real ")
        ModelSettingsFile(settingsFile).save(existing)
        val before = settingsFile.readText()
        val outcome = save(kept.copy(headers = mapOf("X-Team" to "team-pa-test-not-real")))
        assertEquals(
            listOf<Any>(SetupOutcome.Invalid(listOf(FormProblem.KEY_IN_OTHER_FIELD)), 0, before),
            listOf(outcome, provider.requests.size, settingsFile.readText()),
        )
    }

    @Test
    fun switchingTheProtocolOnTheSameOriginKeepsTheStoredKeyAndSendsItTheNewProtocolsWay() {
        val oldRef = SecretRef("api-key/custom/old")
        val openAi = gateway.copy(protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS).profile(Credential.ApiKey(oldRef))
        val existing =
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile = openAi)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(openAi.id, SettingsFixtures.MAIN)),
            )
        services.credentials.put(oldRef, OTHER_KEY)
        ModelSettingsFile(settingsFile).save(existing)
        val elsewhere = provider.baseUrl.replace("127.0.0.1", "localhost")
        check(elsewhere != provider.baseUrl) { provider.baseUrl }

        val moved = save(gateway.copy(baseUrl = elsewhere, apiKey = "", lightModel = ""))
        assertEquals(
            listOf<Any>(SetupOutcome.Invalid(listOf(FormProblem.KEY_MISSING)), 0),
            listOf(moved, provider.requests.size),
        )
        val switched = save(gateway.copy(apiKey = "", lightModel = "")) as SetupOutcome.Saved
        val profile =
            switched.settings.providers
                .single()
                .profile
        assertEquals(
            listOf(ModelProtocol.ANTHROPIC_MESSAGES, Credential.ApiKey(oldRef), listOf(OTHER_KEY, OTHER_KEY)),
            listOf(profile.protocol, profile.credential, provider.requests.map { it.apiKey }),
        )
    }

    @Test
    fun aGatewayIsCheckedWithCoresProbeAndSavedWithItsListedWindowsAndNoRequestOptions() {
        val outcome = save(gateway) as SetupOutcome.Saved
        assertEquals(
            listOf("GET /v1/models", "POST /v1/messages", "GET /v1/models", "POST /v1/messages"),
            provider.requests.map { "${it.method} ${it.path}" },
        )
        assertEquals(listOf("gateway-main", "gateway-light"), provider.requests.mapNotNull { it.model })
        assertTrue(provider.requests.all { it.apiKey == KEY })

        val stored = outcome.settings.providers.single()
        assertEquals(ModelProtocol.ANTHROPIC_MESSAGES, stored.profile.protocol)
        assertNull(stored.wire)
        val ref = (stored.profile.credential as Credential.ApiKey).secretRef
        assertTrue(ref.value, ref.value.startsWith("api-key/custom/"))
        val models = stored.models.associate { it.id.value to it.capabilities }
        assertEquals(
            mapOf("gateway-main" to 200_000, "gateway-light" to 32_000),
            models.mapValues { it.value.contextTokens },
        )
        assertEquals(mapOf("gateway-main" to true, "gateway-light" to false), models.mapValues { it.value.vision })
        assertTrue(models.values.all { it.verified == setOf(VerifiedCapability.TOOL_CALL) })
        assertEquals(
            mapOf(
                ModelRole.MAIN to RoleBinding(ProviderId("custom"), ModelId("gateway-main")),
                ModelRole.LIGHT to RoleBinding(ProviderId("custom"), ModelId("gateway-light")),
            ),
            outcome.settings.roles,
        )

        assertFalse(settingsFile.readText().contains(KEY))
        assertEquals(1, keyFiles.size)
        assertEquals(KEY, runBlocking { services.credentials.secret(Credential.ApiKey(ref), rejected = null)?.value })
        val state = services.state.value as SettingsState.Ready
        assertEquals(outcome.settings, state.settings)
        assertEquals(mapOf(ProviderId("custom") to CredentialStatus.PRESENT), state.keys)
        assertEquals(state, runBlocking { services.reload() })
    }

    @Test
    fun aFailedListingWritesNothingAndItsMessageHasTheKeyMasked() {
        provider.listingStatus = 401
        val outcome = save(gateway) as SetupOutcome.Failed
        val failed = outcome.checks.single().result as CheckReport.Failed
        assertEquals(CheckStep.LIST_MODELS, failed.step)
        assertEquals(ModelErrorKind.AUTH, failed.kind)
        assertTrue(failed.message, failed.message.contains("invalid x-api-key ***"))
        assertFalse(failed.message.contains(KEY))
        assertEquals(1, provider.requests.size)
        assertNothingWritten()
    }

    @Test
    fun aFailedTrialWritesNothingAndSaysWhichStep() {
        provider.trialStatus = 404
        val outcome = save(gateway) as SetupOutcome.Failed
        val failed = outcome.checks.single().result as CheckReport.Failed
        assertEquals(CheckStep.TOOL_CALL, failed.step)
        assertEquals(ModelErrorKind.INVALID_REQUEST, failed.kind)
        assertNothingWritten()
    }

    @Test
    fun aBlankKeyKeepsTheStoredAnthropicKeyAndANewOneReplacesIt() {
        val first = save(gateway) as SetupOutcome.Saved
        val kept = save(gateway.copy(apiKey = "")) as SetupOutcome.Saved
        assertEquals(first.credential(), kept.credential())
        assertTrue(provider.requests.all { it.apiKey == KEY })

        val replaced = save(gateway.copy(apiKey = OTHER_KEY)) as SetupOutcome.Saved
        val oldRef = (first.credential() as Credential.ApiKey).secretRef
        val newRef = (replaced.credential() as Credential.ApiKey).secretRef
        assertTrue(newRef != oldRef)
        assertEquals(CredentialStatus.MISSING, services.credentials.status(oldRef))
        assertEquals(CredentialStatus.PRESENT, services.credentials.status(newRef))
        assertEquals(1, keyFiles.size)
        assertTrue(provider.requests.takeLast(4).all { it.apiKey == OTHER_KEY })
    }

    @Test
    fun theClaudeApisModelsStartFromThePresetAndAreSavedWithItsCapabilities() {
        val seen = mutableListOf<Seen>()
        val claude =
            ModelServices(
                files,
                noBackup,
                cipher,
                checks = ProviderChecks(anthropic = { credentials -> passing(credentials, seen) }),
            )
        val form =
            ProviderForm
                .start(null)
                .copy(
                    baseUrl = AnthropicPresets.OFFICIAL_BASE_URL,
                    protocol = ModelProtocol.ANTHROPIC_MESSAGES,
                    apiKey = KEY,
                    mainModel = AnthropicPresets.MAIN_MODEL.value,
                    lightModel = AnthropicPresets.LIGHT_MODEL.value,
                )
        val outcome = save(form, on = claude) as SetupOutcome.Saved

        val models = listOf(AnthropicPresets.MAIN_MODEL, AnthropicPresets.LIGHT_MODEL)
        assertEquals(models, seen.map { it.model })
        assertEquals(models.map { AnthropicPresets.capabilities(it) }, seen.map { it.capabilities })
        assertEquals(listOf(KEY, KEY), seen.map { it.key })
        val stored = outcome.settings.providers.single()
        assertTrue(seen.all { it.profile == stored.profile })
        assertNull(stored.wire)
        val verified = setOf(VerifiedCapability.TOOL_CALL)
        assertEquals(
            models.map { checkNotNull(AnthropicPresets.capabilities(it)).copy(verified = verified) },
            stored.models.map { it.capabilities },
        )
        assertEquals(listOf(1_000_000, 1_000_000), stored.models.map { it.capabilities.contextTokens })
        assertEquals(outcome.settings, (runBlocking { claude.reload() } as SettingsState.Ready).settings)
    }

    @Test
    fun theListedWindowComesBeforeThePresetsForAModelThePresetKnows() {
        provider.listing = listing(HAIKU_LISTED)
        val outcome = save(gateway.copy(lightModel = AnthropicPresets.LIGHT_MODEL.value)) as SetupOutcome.Saved
        assertEquals(HAIKU_LISTED, windowOf(outcome, AnthropicPresets.LIGHT_MODEL))
        assertTrue(provider.requests.any { it.model == AnthropicPresets.LIGHT_MODEL.value })
    }

    @Test
    fun withoutAListingThePresetsWindowComesBeforeTheOneSavedBefore() {
        val form = gateway.copy(lightModel = AnthropicPresets.LIGHT_MODEL.value)
        provider.listing = listing(HAIKU_LISTED)
        val first = save(form) as SetupOutcome.Saved
        assertEquals(HAIKU_LISTED, windowOf(first, AnthropicPresets.LIGHT_MODEL))

        provider.listingStatus = 404
        val second = save(form) as SetupOutcome.Saved
        val preset = checkNotNull(AnthropicPresets.capabilities(AnthropicPresets.LIGHT_MODEL)).contextTokens
        assertEquals(preset, windowOf(second, AnthropicPresets.LIGHT_MODEL))
        assertTrue(preset != HAIKU_LISTED)
    }

    /**
     * Each saved window says where it came from: the provider's list, the form (main model only),
     * what the app knows of the model, or the default when nothing named one.
     */
    @Test
    fun eachSavedWindowSaysWhereItCameFrom() {
        provider.listing = listing(HAIKU_LISTED)
        val listed = save(gateway.copy(lightModel = AnthropicPresets.LIGHT_MODEL.value)) as SetupOutcome.Saved
        provider.listingStatus = 404
        val unlisted =
            save(
                gateway.copy(
                    lightModel = AnthropicPresets.LIGHT_MODEL.value,
                    visionModel = "gateway-seeing",
                    visionImages = true,
                    contextTokens = 250_000,
                ),
            ) as SetupOutcome.Saved
        assertEquals(
            listOf(
                mapOf(
                    "gateway-main" to (200_000 to WindowSource.LISTING),
                    AnthropicPresets.LIGHT_MODEL.value to (HAIKU_LISTED to WindowSource.LISTING),
                ),
                mapOf(
                    "gateway-main" to (250_000 to WindowSource.FORM),
                    AnthropicPresets.LIGHT_MODEL.value to (1_000_000 to WindowSource.KNOWN_MODEL),
                    "gateway-seeing" to (ProviderForm.DEFAULT_CONTEXT_TOKENS to WindowSource.DEFAULT),
                ),
            ),
            listOf(listed, unlisted).map { saved ->
                saved.settings.providers
                    .single()
                    .models
                    .associate { it.id.value to (it.capabilities.contextTokens to it.windowSource) }
            },
        )
        // The checks the page shows carry the same sources.
        assertEquals(
            listOf(WindowSource.FORM, WindowSource.KNOWN_MODEL, WindowSource.DEFAULT),
            unlisted.checks.map { it.windowSource },
        )
    }

    @Test
    fun aListedWindowBelowTheFloorFailsTheModelWhateverTheFormSaysAndWritesNothing() {
        val opus = AnthropicPresets.MAIN_MODEL
        val claude = ProviderForm.start(FormPreset.Anthropic).copy(apiKey = KEY, lightModel = "")
        assertEquals(opus.value, claude.mainModel)
        val forms =
            mapOf(
                "no window in the form" to claude,
                "a window in the form" to claude.copy(contextTokens = 200_000),
            )
        // Collected first, so every form that saves something, or fails otherwise, is reported.
        val seen =
            forms.mapValues { (_, form) ->
                val root = temp.newFolder()
                val checks = listing(opus, FLOOR - 1)
                val on = ModelServices(root.dir("files"), root.dir("no_backup"), cipher, checks = checks)
                val outcome = save(form, on)
                val result = (outcome as? SetupOutcome.Failed)?.checks?.single()?.result as? CheckReport.Failed
                listOf(
                    outcome.javaClass.simpleName,
                    result?.step,
                    result?.kind,
                    result?.window,
                    root.walk().filter { it.isFile }.toList(),
                    on.state.value,
                )
            }
        val failed =
            listOf(
                "Failed",
                CheckStep.LIST_MODELS,
                null,
                ShortWindow(opus, FLOOR - 1, FLOOR.toLong()),
                emptyList<File>(),
                SettingsState.Ready(null, emptyMap()),
            )
        assertEquals(forms.mapValues { failed }, seen)
    }

    @Test
    fun aListedWindowBelowTheFloorFailsAtTheListingWithoutATrialWhateverTheTrialWouldSay() {
        provider.listing = """{"data":[{"id":"gateway-main","max_input_tokens":1}],"has_more":false}"""
        val seen =
            listOf(200, 400).map { trial ->
                provider.trialStatus = trial
                provider.requests.clear()
                // Compared, not cast: an outcome or a check of another type fails the assertion.
                val outcome = save(gateway.copy(lightModel = "")) as? SetupOutcome.Failed
                val result = outcome?.checks?.single()?.result
                val failed = result as? CheckReport.Failed
                listOf(
                    failed?.step,
                    failed?.kind,
                    failed?.window,
                    result?.let(::stepsOf)?.map { it.step to it.state },
                    provider.requests.map { "${it.method} ${it.path}" },
                )
            }
        val atTheListing =
            listOf(
                CheckStep.LIST_MODELS,
                null,
                ShortWindow(ModelId("gateway-main"), 1, MIN_CONTEXT_TOKENS.toLong()),
                listOf(CheckStep.LIST_MODELS to StepState.FAILED, CheckStep.TOOL_CALL to StepState.NOT_RUN),
                listOf("GET /v1/models"),
            )
        assertEquals(listOf(atTheListing, atTheListing), seen)
        assertNothingWritten()
    }

    @Test
    fun aMainWindowAtTheCompactionThresholdIsInvalidWithTheFloorItWasComparedWith() {
        val claude = ProviderForm.start(FormPreset.Anthropic).copy(apiKey = KEY, contextTokens = FLOOR - 1)
        assertEquals(
            SetupOutcome.Invalid(listOf(FormProblem.CONTEXT_BELOW_COMPACTION), FLOOR.toLong()),
            save(claude),
        )
        assertEquals(emptyList<FakeAnthropicProvider.Seen>(), provider.requests)
    }

    @Test
    fun aListedWindowAtTheFloorIsSaved() {
        val opus = AnthropicPresets.MAIN_MODEL
        val claude = ProviderForm.start(FormPreset.Anthropic).copy(apiKey = KEY, lightModel = "")
        val on = ModelServices(files, noBackup, cipher, checks = listing(opus, FLOOR))
        assertEquals(FLOOR, windowOf(save(claude, on) as SetupOutcome.Saved, opus))
    }

    @Test
    fun whatTheListingSaysOfImagesComesBeforeThePresetsForAModelThePresetKnows() {
        val light = AnthropicPresets.LIGHT_MODEL
        assertEquals(true, AnthropicPresets.capabilities(light)?.vision)
        provider.listing = listing(HAIKU_LISTED, lightImages = false)
        val outcome = save(gateway.copy(lightModel = light.value)) as SetupOutcome.Saved
        val saved =
            outcome.settings.providers
                .single()
                .models
                .single { it.id == light }
        assertEquals(false, saved.capabilities.vision)
    }

    /**
     * A listing of the gateway's main model and the preset's light model, with [lightWindow] and,
     * when not `null`, whether it takes images ([lightImages]).
     */
    private fun listing(
        lightWindow: Int,
        lightImages: Boolean? = null,
    ): String {
        val images = lightImages?.let { ""","capabilities":{"image_input":{"supported":$it}}""" }.orEmpty()
        return """{"data":[{"id":"gateway-main","max_input_tokens":200000},""" +
            """{"id":"${AnthropicPresets.LIGHT_MODEL.value}","max_input_tokens":$lightWindow$images}],""" +
            """"has_more":false}"""
    }

    private fun windowOf(
        outcome: SetupOutcome.Saved,
        model: ModelId,
    ): Int =
        outcome.settings.providers
            .single()
            .models
            .single { it.id == model }
            .capabilities.contextTokens

    /**
     * Checks that answer like core's probe with a listing of [model] alone, giving it [window]:
     * below the floor they are given, [model] fails at the listing; anything else passes.
     */
    private fun listing(
        model: ModelId,
        window: Int,
    ) = ProviderChecks(anthropic = { _ ->
        AnthropicCheck { profile, candidate, capabilities, floor ->
            if (candidate == model && window < floor) {
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.LIST_MODELS,
                    null,
                    "below the floor",
                    window = AnthropicWindowBelowFloor(candidate, window, floor),
                )
            } else {
                AnthropicProbeResult.Passed(
                    models = listOf(AnthropicListedModel(model, window)),
                    capabilities = capabilities.copy(verified = setOf(VerifiedCapability.TOOL_CALL)),
                    candidateListed = candidate == model,
                    settings = AnthropicSettings.defaultsFor(profile, candidate),
                )
            }
        }
    })

    private fun File.dir(name: String): File = File(this, name).also { it.mkdir() }

    /** A check that passes like core's probe without a listing, and notes what it was given. */
    private fun passing(
        credentials: CredentialResolver,
        seen: MutableList<Seen>,
    ) = AnthropicCheck { profile, model, capabilities, _ ->
        seen += Seen(profile, model, capabilities, credentials.secret(profile.credential, rejected = null)?.value)
        AnthropicProbeResult.Passed(
            models = null,
            capabilities = capabilities.copy(verified = capabilities.verified + VerifiedCapability.TOOL_CALL),
            candidateListed = null,
            settings = AnthropicSettings.defaultsFor(profile, model),
        )
    }

    private data class Seen(
        val profile: ProviderProfile,
        val model: ModelId,
        val capabilities: ModelCapabilities,
        val key: String?,
    )

    private fun assertNothingWritten() {
        assertFalse(settingsFile.exists())
        assertEquals(emptyList<File>(), keyFiles)
        assertEquals(SettingsState.Ready(null, emptyMap()), services.state.value)
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"
        const val OTHER_KEY = "sk-test-second-not-a-real-key"
        const val HAIKU_LISTED = 300_000

        /** The smallest window the Claude API's main model runs with: one above where the server compacts. */
        const val FLOOR = 150_001
    }
}
