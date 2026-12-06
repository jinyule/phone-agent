package dev.phoneagent.app.model.setup

import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.openai.ProviderPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormCheckTest {
    private val deepseek =
        ProviderForm.start(FormPreset.OpenAi(ProviderPresets.DEEPSEEK)).copy(apiKey = KEY, mainModel = "deepseek-chat")
    private val custom =
        ProviderForm
            .start(
                null,
            ).copy(baseUrl = "http://192.168.1.5:11434/v1", auth = AuthChoice.NONE, mainModel = "qwen3:8b")

    private fun problems(
        form: ProviderForm,
        hasStoredKey: Boolean = false,
        key: String? = null,
    ) = FormCheck.problems(form, hasStoredKey, key)

    @Test
    fun presetsThatNeedNoKeyStartWithoutAuthenticationAndOthersWithAKey() {
        for (preset in FormPreset.ALL) {
            val start = ProviderForm.start(preset)
            assertEquals(preset.id, if (preset.needsKey) AuthChoice.API_KEY else AuthChoice.NONE, start.auth)
            assertEquals(preset.baseUrl, start.baseUrl)
            assertEquals(preset.protocol, start.effectiveProtocol)
        }
        assertEquals(AuthChoice.NONE, ProviderForm.start(FormPreset.OpenAi(ProviderPresets.OLLAMA)).auth)
        assertEquals(AuthChoice.NONE, ProviderForm.start(FormPreset.OpenAi(ProviderPresets.LM_STUDIO)).auth)
        assertEquals(AuthChoice.API_KEY, ProviderForm.start(null).auth)
    }

    @Test
    fun validFormsHaveNoProblems() {
        assertEquals(emptyList<FormProblem>(), problems(deepseek))
        assertEquals(emptyList<FormProblem>(), problems(custom))
    }

    @Test
    fun aKeyAnywhereInAFieldThatIsSentShownOrSavedIsAProblem() {
        val form =
            custom.copy(
                headers = mapOf("X-Team" to "phone"),
                lightModel = "qwen3:4b",
                visionModel = "qwen-vl",
                visionImages = true,
            )
        val fields =
            mapOf(
                "address" to form.copy(baseUrl = "http://192.168.1.5:11434/$KEY/v1"),
                "main" to form.copy(mainModel = "qwen3-$KEY"),
                "light" to form.copy(lightModel = KEY),
                "vision" to form.copy(visionModel = "$KEY:7b"),
                "header name" to form.copy(headers = mapOf("X-$KEY" to "phone")),
                "header value" to form.copy(headers = mapOf("X-Team" to "team-$KEY")),
            )
        val found = fields.mapValues { (_, it) -> FormProblem.KEY_IN_OTHER_FIELD in problems(it, key = KEY) }
        assertEquals(fields.mapValues { true }, found)
        assertEquals(emptyList<FormProblem>(), problems(form, key = KEY))
        assertEquals(emptyList<FormProblem>(), problems(form.copy(mainModel = "qwen3-$KEY")))
        assertEquals(listOf(FormProblem.KEY_IN_OTHER_FIELD), problems(form.copy(mainModel = "phone-1"), key = "e-1"))
    }

    @Test
    fun aKeyIsFoundInTheShapeTheAddressAndHeaderNamesTakeOnTheWire() {
        val key = "pa-test-not-real"
        val form = custom.copy(auth = AuthChoice.API_KEY, apiKey = key)
        val shapes =
            mapOf(
                "host in capitals" to form.copy(baseUrl = "https://PA-TEST-NOT-REAL.example.com/v1"),
                "path with an escaped letter" to form.copy(baseUrl = "http://192.168.1.5:11434/%70a-test-not-real"),
                "path with an escaped dash" to form.copy(baseUrl = "http://192.168.1.5:11434/pa%2Dtest-not-real/v1"),
                "header name in capitals" to form.copy(headers = mapOf("X-PA-TEST-NOT-REAL" to "phone")),
            )
        val found = shapes.mapValues { (_, it) -> FormProblem.KEY_IN_OTHER_FIELD in problems(it, key = key) }
        assertEquals(shapes.mapValues { true }, found)
        // Model names and header values are sent as written: another case is another text.
        val asWritten =
            listOf(
                form.copy(mainModel = key.uppercase()),
                form.copy(headers = mapOf("X-Team" to "team-${key.uppercase()}")),
            )
        assertEquals(asWritten.map { emptyList<FormProblem>() }, asWritten.map { problems(it, key = key) })
    }

    @Test
    fun aKeyIsFoundInTheAddressTheHttpClientSendsForTheOneWritten() {
        val found =
            SENT_ADDRESS_SHAPES.mapValues { (_, shape) ->
                val form = custom.copy(baseUrl = shape.baseUrl, auth = AuthChoice.API_KEY, apiKey = shape.key)
                problems(form, key = shape.key)
            }
        assertEquals(SENT_ADDRESS_SHAPES.mapValues { listOf(FormProblem.KEY_IN_OTHER_FIELD) }, found)
    }

    @Test
    fun aKeyBelowEightCharactersGetsTheShortKeyHint() {
        assertEquals(listOf(FormHint.ShortKey), FormCheck.hints(deepseek.copy(apiKey = "1234567")))
        assertEquals(listOf(FormHint.ShortKey), FormCheck.hints(deepseek.copy(apiKey = " x ")))
        assertEquals(emptyList<FormHint>(), FormCheck.hints(deepseek.copy(apiKey = "12345678")))
        assertEquals(emptyList<FormHint>(), FormCheck.hints(deepseek.copy(apiKey = "")))
        assertEquals(emptyList<FormHint>(), FormCheck.hints(deepseek.copy(apiKey = "x", auth = AuthChoice.NONE)))
    }

    @Test
    fun aCustomFormOnAnOfficialAddressGetsThePresetHint() {
        val official = custom.copy(baseUrl = "https://api.deepseek.com", auth = AuthChoice.API_KEY, apiKey = KEY)
        assertEquals(listOf(FormHint.UsePreset(FormPreset.OpenAi(ProviderPresets.DEEPSEEK))), FormCheck.hints(official))
        assertEquals(
            listOf(FormHint.UsePreset(FormPreset.OpenAi(ProviderPresets.KIMI))),
            FormCheck.hints(official.copy(baseUrl = "https://api.moonshot.ai/v1")),
        )
        assertEquals(emptyList<FormHint>(), FormCheck.hints(deepseek))
        assertEquals(emptyList<FormHint>(), FormCheck.hints(custom))
    }

    @Test
    fun theChipsAreOpenAiAndAnthropicThenTheOtherPresets() {
        assertEquals(
            listOf("openai", "anthropic") + ProviderPresets.ALL.drop(1).map { it.id },
            FormPreset.ALL.map { it.id },
        )
        assertEquals(FormPreset.Anthropic, FormPreset.byId("anthropic"))
        assertEquals(FormPreset.OpenAi(ProviderPresets.DEEPSEEK), FormPreset.byId("deepseek"))
        assertEquals(null, FormPreset.byId("nope"))
    }

    @Test
    fun theAnthropicPresetStartsOnTheClaudeApiWithItsDefaultModels() {
        val start = ProviderForm.start(FormPreset.Anthropic)
        assertEquals("anthropic", start.presetId)
        assertEquals(AnthropicPresets.OFFICIAL_BASE_URL, start.baseUrl)
        assertEquals(ModelProtocol.ANTHROPIC_MESSAGES, start.effectiveProtocol)
        assertEquals(AuthChoice.API_KEY, start.auth)
        assertEquals(listOf("claude-opus-5-5", "claude-haiku-5-5"), start.models)
        assertTrue(start.visionImages)
        assertEquals(listOf(FormProblem.KEY_MISSING), problems(start))
        assertEquals(emptyList<FormProblem>(), problems(start.copy(apiKey = KEY)))
        val ref = Credential.ApiKey(SecretRef("api-key/anthropic/1"))
        assertEquals(AnthropicPresets.profile(ProviderId("anthropic"), ref), start.profile(ref))
    }

    @Test
    fun switchingToAnthropicFillsInItsModelsOnlyWhenNoneAreTyped() {
        val switched = deepseek.switchedTo(FormPreset.Anthropic)
        assertEquals(listOf("deepseek-chat"), switched.models)
        assertFalse(switched.visionImages)
        assertEquals("", switched.apiKey)
        val blank = deepseek.copy(mainModel = " ").switchedTo(FormPreset.Anthropic)
        assertEquals(listOf("claude-opus-5-5", "claude-haiku-5-5"), blank.models)
        assertTrue(blank.visionImages)
        // A light model alone is typed, so nothing is filled in.
        val light = deepseek.copy(mainModel = "", lightModel = "small")
        assertEquals(listOf("small"), light.switchedTo(FormPreset.Anthropic).models)
    }

    @Test
    fun aCustomFormOnTheClaudeApisHostSuggestsTheAnthropicPreset() {
        val official =
            custom.copy(
                baseUrl = AnthropicPresets.OFFICIAL_BASE_URL,
                protocol = ModelProtocol.ANTHROPIC_MESSAGES,
                auth = AuthChoice.API_KEY,
                apiKey = KEY,
                mainModel = "claude-opus-5-5",
            )
        assertEquals(listOf(FormHint.UsePreset(FormPreset.Anthropic), FormHint.ServerSideOn), FormCheck.hints(official))
        // An address with /v1 added is the usual mistake: same host, and the preset's address fixes it.
        val path = official.copy(baseUrl = "https://API.anthropic.com/v1")
        assertEquals(listOf(FormHint.UsePreset(FormPreset.Anthropic)), FormCheck.hints(path))
        val switched = path.switchedTo(FormPreset.Anthropic)
        assertEquals(AnthropicPresets.OFFICIAL_BASE_URL, switched.baseUrl)
        assertEquals(KEY, switched.apiKey)
        val lookalike = official.copy(baseUrl = "https://api.anthropic.com.example")
        assertEquals(emptyList<FormHint>(), FormCheck.hints(lookalike))
    }

    @Test
    fun theServerSideLineShowsOnTheClaudeApiWithAModelThatTurnsItOn() {
        val claude = ProviderForm.start(FormPreset.Anthropic).copy(apiKey = KEY)
        assertEquals(listOf(FormHint.ServerSideOn), FormCheck.hints(claude))
        assertEquals(listOf(FormHint.ServerSideOn), FormCheck.hints(claude.copy(mainModel = "claude-3-x")))
        assertEquals(
            emptyList<FormHint>(),
            FormCheck.hints(claude.copy(mainModel = "claude-3-x", lightModel = "")),
        )
        assertEquals(emptyList<FormHint>(), FormCheck.hints(claude.copy(baseUrl = GATEWAY)))
        assertEquals(emptyList<FormHint>(), FormCheck.hints(deepseek))
    }

    @Test
    fun onTheClaudeApiTheMainWindowMustBeAboveTheCompactionThreshold() {
        val claude = ProviderForm.start(FormPreset.Anthropic).copy(apiKey = KEY)
        assertEquals(listOf(FormProblem.CONTEXT_BELOW_COMPACTION), problems(claude.copy(contextTokens = 150_000)))
        assertEquals(emptyList<FormProblem>(), problems(claude.copy(contextTokens = 150_001)))
        // A gateway compacts on the client, and a model the preset does not know gets no compaction.
        assertEquals(emptyList<FormProblem>(), problems(claude.copy(baseUrl = GATEWAY, contextTokens = 150_000)))
        assertEquals(emptyList<FormProblem>(), problems(claude.copy(mainModel = "claude-3-x", contextTokens = 150_000)))
        // Below the loop's minimum it is that problem only; an address that makes no profile is its own.
        assertEquals(listOf(FormProblem.CONTEXT_INVALID), problems(claude.copy(contextTokens = 1)))
        assertEquals(
            listOf(FormProblem.BASE_URL_INVALID),
            problems(claude.copy(baseUrl = "nope", contextTokens = 150_000)),
        )
    }

    @Test
    fun theCompactionFloorIsTheOneTheWindowWasComparedWithAndOnlyWhenBelowIt() {
        val claude = ProviderForm.start(FormPreset.Anthropic).copy(apiKey = KEY)
        val windows = listOf(150_000, 150_001, 1, null)
        assertEquals(
            listOf(150_001L, null, null, null),
            windows.map { FormCheck.compactionFloor(claude.copy(contextTokens = it)) },
        )
        assertEquals(null, FormCheck.compactionFloor(claude.copy(baseUrl = GATEWAY, contextTokens = 150_000)))
        assertEquals(null, FormCheck.compactionFloor(claude.copy(baseUrl = "nope", contextTokens = 150_000)))
    }

    @Test
    fun aKeyIsNeededUnlessOneIsStored() {
        val blank = deepseek.copy(apiKey = "  ")
        assertEquals(listOf(FormProblem.KEY_MISSING), problems(blank))
        assertEquals(emptyList<FormProblem>(), problems(blank, hasStoredKey = true))
        assertEquals(listOf(FormProblem.KEY_NOT_HEADER_SAFE), problems(deepseek.copy(apiKey = "sk-test-é-not-real")))
        assertEquals(listOf(FormProblem.KEY_NOT_HEADER_SAFE), problems(deepseek.copy(apiKey = "sk-test\tnot-real")))
    }

    @Test
    fun modelsAreCheckedAsModelIds() {
        assertEquals(listOf(FormProblem.MAIN_MODEL_MISSING), problems(deepseek.copy(mainModel = " ")))
        assertEquals(listOf(FormProblem.MODEL_ID_INVALID), problems(deepseek.copy(lightModel = "x".repeat(257))))
        assertEquals(
            listOf("deepseek-chat", "small"),
            deepseek.copy(lightModel = " small ", visionModel = "deepseek-chat").models,
        )
    }

    @Test
    fun addressesAndHeadersAreCheckedLikeProfiles() {
        assertEquals(listOf(FormProblem.BASE_URL_INVALID), problems(custom.copy(baseUrl = "http://example.com/v1")))
        assertEquals(listOf(FormProblem.BASE_URL_INVALID), problems(custom.copy(baseUrl = "https://example.com/v1/")))
        assertEquals(listOf(FormProblem.BASE_URL_INVALID), problems(deepseek.copy(baseUrl = "")))
        assertEquals(listOf(FormProblem.HEADER_INVALID), problems(custom.copy(headers = mapOf("X-Api-Key" to "v"))))
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(headers = mapOf("X-Org" to "team"))))
    }

    @Test
    fun addressesAndHeaderValuesTheHttpClientRefusesAreProblems() {
        // Every cell is collected first, so one run shows each that is let through.
        val addresses =
            listOf(
                "http://127.0.0.1:0/v1",
                "http://127.0.0.1:65536/v1",
                "http://127.0.0.1:99999/v1",
                "https://example.com:99999/v1",
            ).associateWith { problems(custom.copy(baseUrl = it)) }
        val values =
            listOf("caf\u00e9", "line\nbreak", "\u0000", "\u007f")
                .associate { "header $it" to problems(custom.copy(headers = mapOf("X-Note" to it))) }
        assertEquals(
            addresses.mapValues { listOf(FormProblem.BASE_URL_INVALID) } +
                values.mapValues { listOf(FormProblem.HEADER_INVALID) },
            addresses + values,
        )
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(baseUrl = "http://127.0.0.1:65535/v1")))
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(headers = mapOf("X-Note" to "a\tb ~"))))
    }

    @Test
    fun anotherPresetDropsTheTypedKey() {
        val kimi = deepseek.switchedTo(FormPreset.OpenAi(ProviderPresets.KIMI))
        assertEquals(ProviderPresets.KIMI.baseUrl, kimi.baseUrl)
        assertEquals("", kimi.apiKey)
        assertEquals("deepseek-chat", kimi.mainModel)
        // Custom keeps the address, and with it the key.
        assertEquals(KEY, deepseek.switchedTo(null).apiKey)
        assertEquals(KEY, deepseek.switchedTo(FormPreset.OpenAi(ProviderPresets.DEEPSEEK)).apiKey)
    }

    @Test
    fun theUsePresetHintKeepsTheTypedKey() {
        val official = custom.copy(baseUrl = "https://api.deepseek.com", auth = AuthChoice.API_KEY, apiKey = KEY)
        val hint = FormCheck.hints(official).single() as FormHint.UsePreset
        val switched = official.switchedTo(hint.preset)
        assertEquals("deepseek", switched.presetId)
        assertEquals(KEY, switched.apiKey)
    }

    @Test
    fun theContextWindowIsRefusedBelowTheLoopsMinimumOnly() {
        assertEquals(listOf(FormProblem.CONTEXT_INVALID), problems(custom.copy(contextTokens = MIN_CONTEXT_TOKENS - 1)))
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(contextTokens = MIN_CONTEXT_TOKENS)))
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(contextTokens = null)))
    }

    @Test
    fun otherProblems() {
        assertEquals(listOf(FormProblem.UNKNOWN_PRESET), problems(deepseek.copy(presetId = "nope")))
        assertEquals(listOf(FormProblem.PROTOCOL_UNSUPPORTED), problems(custom.copy(protocol = ModelProtocol.EXTERNAL)))
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(protocol = ModelProtocol.ANTHROPIC_MESSAGES)))
        assertEquals(listOf(FormProblem.CONTEXT_INVALID), problems(custom.copy(contextTokens = 0)))
        assertEquals(listOf(FormProblem.VISION_NEEDS_IMAGES), problems(custom.copy(visionModel = "llava")))
        assertEquals(emptyList<FormProblem>(), problems(custom.copy(visionModel = "llava", visionImages = true)))
    }

    @Test
    fun profilesComeFromThePresetOrTheCustomFields() {
        val ref = SecretRef("api-key/deepseek/1")
        val preset = deepseek.copy(baseUrl = " https://api.deepseek.com ").profile(Credential.ApiKey(ref))
        assertEquals(ProviderPresets.DEEPSEEK.profile(preset.id, Credential.ApiKey(ref)), preset)
        val local =
            custom
                .copy(
                    protocol = ModelProtocol.OPENAI_RESPONSES,
                    headers = mapOf("X-Org" to "team"),
                ).profile(Credential.None)
        assertEquals("custom", local.id.value)
        assertEquals("192.168.1.5", local.displayName)
        assertEquals(ModelProtocol.OPENAI_RESPONSES, local.protocol)
        assertEquals(mapOf("X-Org" to "team"), local.headers)
        assertEquals(null, local.preset)
    }

    @Test
    fun theKeyIsNotInToString() {
        assertFalse(deepseek.toString().contains(KEY))
        assertTrue(deepseek.toString().contains("<${KEY.length} chars>"))
    }

    private companion object {
        const val GATEWAY = "http://127.0.0.1:3425"
        const val KEY = "sk-test-not-a-real-key"
    }
}
