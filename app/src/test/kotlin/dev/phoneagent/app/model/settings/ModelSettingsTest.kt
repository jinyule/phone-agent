package dev.phoneagent.app.model.settings

import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.planSettings
import dev.phoneagent.app.model.settings.SettingsFixtures.DEEPSEEK
import dev.phoneagent.app.model.settings.SettingsFixtures.MAIN
import dev.phoneagent.app.model.settings.SettingsFixtures.REF
import dev.phoneagent.app.model.settings.SettingsFixtures.SEEING
import dev.phoneagent.app.model.settings.SettingsFixtures.SMALL
import dev.phoneagent.app.model.settings.SettingsFixtures.profile
import dev.phoneagent.app.model.settings.SettingsFixtures.provider
import dev.phoneagent.app.model.settings.SettingsFixtures.settings
import dev.phoneagent.app.model.settings.SettingsFixtures.verified
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.openai.ChatQuirks
import dev.phoneagent.core.model.openai.LeakedCallFormat
import dev.phoneagent.core.model.openai.ProviderPresets
import dev.phoneagent.core.model.openai.WireOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Load-time validation of `model-settings.json`: each rule has a failing case. */
class ModelSettingsTest {
    private val json = Json { encodeDefaults = true }

    private fun text(settings: ModelSettings) = json.encodeToString(serializer<ModelSettings>(), settings)

    private fun problemOf(settings: ModelSettings): SettingsProblem? =
        (ModelSettingsFile.parse(text(settings)) as? SettingsLoad.Broken)?.problem

    @Test
    fun validSettingsRoundTripWithTheirOptionsAndRoles() {
        val wire = WireOptions(chat = ChatQuirks(parallelToolCalls = false, streamUsage = false))
        val settings =
            settings(
                providers = listOf(provider(wire = wire)),
                roles =
                    mapOf(
                        ModelRole.MAIN to RoleBinding(DEEPSEEK, MAIN),
                        ModelRole.LIGHT to RoleBinding(DEEPSEEK, SMALL),
                        ModelRole.VISION to RoleBinding(DEEPSEEK, SEEING),
                    ),
            )
        assertEquals(SettingsLoad.Loaded(settings), ModelSettingsFile.parse(text(settings)))
        assertEquals(setOf(REF), settings.refs())
        val stored = Json.parseToJsonElement(text(settings)).jsonObject
        assertEquals(JsonPrimitive(1), stored["version"])
        assertTrue((stored["roles"] as JsonObject).keys == setOf("MAIN", "LIGHT", "VISION"))
    }

    @Test
    fun lightAndVisionFollowMainUnlessTheyHaveTheirOwn() {
        val main = settings()
        assertEquals(RoleBinding(DEEPSEEK, MAIN), main.binding(ModelRole.LIGHT))
        assertEquals(RoleBinding(DEEPSEEK, MAIN), main.binding(ModelRole.VISION))
        val own = settings(roles = main.roles + (ModelRole.LIGHT to RoleBinding(DEEPSEEK, SMALL)))
        assertEquals(RoleBinding(DEEPSEEK, SMALL), own.binding(ModelRole.LIGHT))
    }

    @Test
    fun anotherVersionIsRefused() {
        assertEquals(
            SettingsProblem(SettingsProblemKind.UNSUPPORTED_VERSION, "version"),
            problemOf(settings().copy(version = 2)),
        )
    }

    @Test
    fun duplicateProvidersAndModelsAreRefused() {
        assertEquals(
            SettingsProblemKind.DUPLICATE_PROVIDER,
            problemOf(settings(providers = listOf(provider(), provider())))?.kind,
        )
        val twice = provider(models = listOf(StoredModel(MAIN, verified), StoredModel(MAIN, verified)))
        assertEquals(
            SettingsProblem(SettingsProblemKind.DUPLICATE_MODEL, "providers[0]"),
            problemOf(settings(providers = listOf(twice))),
        )
        val first = provider(profile = profile.copy(id = ProviderId("first")))
        assertEquals(
            SettingsProblem(SettingsProblemKind.DUPLICATE_MODEL, "providers[1]"),
            problemOf(settings(providers = listOf(first, twice))),
        )
    }

    @Test
    fun everyProtocolAProfileCanUseHasAnAdapter() {
        // UNSUPPORTED_PROTOCOL stays for a protocol core adds before the app has an adapter for it.
        val possible =
            ModelProtocol.entries.filter { protocol ->
                runCatching { SettingsFixtures.local.copy(protocol = protocol) }.isSuccess
            }
        assertEquals(SUPPORTED_PROTOCOLS, possible.toSet())
    }

    @Test
    fun anthropicProvidersRoundTripWithoutRequestOptions() {
        for (profile in listOf(SettingsFixtures.claude, SettingsFixtures.gateway)) {
            val settings =
                SettingsFixtures.anthropic(
                    profile = profile,
                    roles =
                        mapOf(
                            ModelRole.MAIN to RoleBinding(profile.id, SettingsFixtures.OPUS),
                            ModelRole.LIGHT to RoleBinding(profile.id, SettingsFixtures.HAIKU),
                        ),
                )
            assertEquals(SettingsLoad.Loaded(settings), ModelSettingsFile.parse(text(settings)))
            val stored = Json.parseToJsonElement(text(settings)).jsonObject
            val provider = (stored["providers"] as JsonArray).single().jsonObject
            assertEquals(JsonNull, provider["wire"])
            assertEquals(JsonPrimitive(1), stored["version"])
        }
        assertEquals(setOf(SettingsFixtures.CLAUDE_REF), SettingsFixtures.anthropic().refs())
    }

    @Test
    fun requestOptionsAreSavedExactlyForTheOpenAiProtocols() {
        val claude = SettingsFixtures.anthropic().providers.single()
        assertEquals(
            SettingsProblem(SettingsProblemKind.OPTIONS_DO_NOT_FIT, "providers[0]"),
            problemOf(SettingsFixtures.anthropic().copy(providers = listOf(claude.copy(wire = WireOptions())))),
        )
        assertEquals(
            SettingsProblem(SettingsProblemKind.OPTIONS_DO_NOT_FIT, "providers[0]"),
            problemOf(settings(listOf(provider().copy(wire = null)))),
        )
    }

    @Test
    fun aChatGptSignInGoesWithChatGptsOwnPresetAndAddressOnly() {
        val plan = planSettings()
        val chatGpt = plan.providers.single()

        fun with(change: (ProviderProfile) -> ProviderProfile) =
            problemOf(plan.copy(providers = listOf(chatGpt.copy(profile = change(chatGpt.profile)))))?.kind

        fun ref(value: String) = Credential.ChatGptPlan(SecretRef(value))

        assertNull(problemOf(plan))
        assertEquals(
            mapOf(
                "another address" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
                "no preset" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
                "another preset" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
                "an API key" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
                "nothing" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
                "the longest ref" to null,
                "a ref too long for a record" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
                "a ref that is not text" to SettingsProblemKind.SIGN_IN_DOES_NOT_FIT,
            ),
            mapOf(
                "another address" to with { it.copy(baseUrl = "https://api.example.test/v1") },
                "no preset" to with { it.copy(preset = null) },
                "another preset" to with { it.copy(preset = ProviderPresets.OPENAI.id) },
                "an API key" to with { it.copy(credential = Credential.ApiKey(PLAN_REF)) },
                "nothing" to with { it.copy(credential = Credential.None) },
                "the longest ref" to with { it.copy(credential = ref("r".repeat(100))) },
                "a ref too long for a record" to with { it.copy(credential = ref("r".repeat(101))) },
                "a ref that is not text" to with { it.copy(credential = ref("chatgpt-" + '\uD800')) },
            ),
        )
    }

    @Test
    fun aChatGptSignInGoesToNoAddressThatOnlyLooksLikeChatGpts() {
        val plan = planSettings()
        val chatGpt = plan.providers.single()
        val kinds =
            listOf(
                "https://api.openai.com/v1",
                "https://api.openai.com/v1x",
                "https://api.openai.com/v1/more",
                "https://api.openai.com.evil.test/v1",
                "https://API.OPENAI.COM/v1",
                "https://api.openai.com/V1",
                "https://api.openai.com",
            ).associateWith { url ->
                val profile = chatGpt.profile.copy(baseUrl = url)
                problemOf(plan.copy(providers = listOf(chatGpt.copy(profile = profile))))?.kind
            }
        assertEquals("https://api.openai.com/v1", chatGpt.profile.baseUrl)
        val expected =
            kinds.mapValues { (url, _) ->
                SettingsProblemKind.SIGN_IN_DOES_NOT_FIT.takeIf {
                    url !=
                        chatGpt.profile.baseUrl
                }
            }
        assertEquals(expected, kinds)
        // With a slash at the end there is not even a profile to check.
        assertThrows(
            IllegalArgumentException::class.java,
        ) { chatGpt.profile.copy(baseUrl = "https://api.openai.com/v1/") }
    }

    @Test
    fun settingsWithoutASignInKeepWhatDoesNotUseIt() {
        val plan = planSettings()
        assertNull("its main model is gone", plan.without(PLAN_REF))
        val keyedLight =
            plan.copy(
                providers = plan.providers + SettingsFixtures.provider(),
                roles =
                    plan.roles + (
                        ModelRole.LIGHT to
                            RoleBinding(
                                SettingsFixtures.DEEPSEEK,
                                SettingsFixtures.SMALL,
                            )
                    ),
            )
        assertNull("no main model is left", keyedLight.without(PLAN_REF))
        assertEquals("another sign-in", plan, plan.without(SecretRef("chatgpt/other")))
        val keyed = SettingsFixtures.settings()
        val both =
            keyed.copy(
                providers = keyed.providers + plan.providers,
                roles = keyed.roles + (ModelRole.VISION to plan.roles.getValue(ModelRole.MAIN)),
            )
        assertEquals(keyed.providers, both.without(PLAN_REF)?.providers)
        assertEquals(keyed.roles - ModelRole.VISION, both.without(PLAN_REF)?.roles)
    }

    /** No form edits a sign-in: shown as one, it would be saved as a custom provider that asks for a key. */
    @Test
    fun theFormOfAChatGptPlanIsANewOne() {
        assertEquals(ProviderForm.start(null), ProviderForm.of(planSettings()))
    }

    @Test
    fun aPresetMustBeOneOfItsProtocols() {
        val claude = SettingsFixtures.anthropic().providers.single()
        val chatClaude = claude.profile.copy(protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS)
        assertEquals(
            SettingsProblem(SettingsProblemKind.UNKNOWN_PRESET, "providers[0]"),
            problemOf(
                SettingsFixtures.anthropic().copy(
                    providers = listOf(claude.copy(profile = chatClaude, wire = WireOptions())),
                ),
            ),
        )
        val anthropicDeepseek =
            profile.copy(protocol = ModelProtocol.ANTHROPIC_MESSAGES, reasoningField = null, echoReasoning = false)
        assertEquals(
            SettingsProblem(SettingsProblemKind.UNKNOWN_PRESET, "providers[0]"),
            problemOf(settings(listOf(provider(profile = anthropicDeepseek).copy(wire = null)))),
        )
    }

    @Test
    fun onTheClaudeApiTheMainWindowMustBeAboveTheCompactionThreshold() {
        fun main(
            profile: ProviderProfile,
            tokens: Int,
        ) = SettingsFixtures.anthropic(profile, listOf(SettingsFixtures.claudeModel(SettingsFixtures.OPUS, tokens)))
        assertEquals(
            SettingsProblem(SettingsProblemKind.MAIN_CONTEXT_TOO_SMALL, "roles.MAIN"),
            problemOf(main(SettingsFixtures.claude, 150_000)),
        )
        assertNull(problemOf(main(SettingsFixtures.claude, 150_001)))
        assertNull("a gateway gets no compaction", problemOf(main(SettingsFixtures.gateway, 150_000)))
        assertEquals(
            SettingsProblem(SettingsProblemKind.MAIN_CONTEXT_TOO_SMALL, "roles.MAIN"),
            problemOf(main(SettingsFixtures.gateway, MIN_CONTEXT_TOKENS - 1)),
        )
        assertNull(problemOf(main(SettingsFixtures.gateway, MIN_CONTEXT_TOKENS)))
        val unknown = ModelId("claude-opus-4-1")
        val older =
            SettingsFixtures.anthropic(
                models = listOf(StoredModel(unknown, verified.copy(contextTokens = 150_000))),
                roles = mapOf(ModelRole.MAIN to RoleBinding(SettingsFixtures.CLAUDE, unknown)),
            )
        assertNull("a model the preset does not know gets no compaction", problemOf(older))
    }

    @Test
    fun onTheClaudeApiTheOtherRolesWindowsMustBeAboveTheCompactionThresholdToo() {
        val small = SettingsFixtures.claudeModel(SettingsFixtures.HAIKU, 150_000)
        for (role in listOf(ModelRole.LIGHT, ModelRole.VISION)) {
            val roles =
                mapOf(
                    ModelRole.MAIN to RoleBinding(SettingsFixtures.CLAUDE, SettingsFixtures.OPUS),
                    role to RoleBinding(SettingsFixtures.CLAUDE, SettingsFixtures.HAIKU),
                )
            val models = listOf(SettingsFixtures.claudeModel(SettingsFixtures.OPUS), small)
            assertEquals(
                SettingsProblem(SettingsProblemKind.CONTEXT_BELOW_SERVER_THRESHOLD, "roles.$role"),
                problemOf(SettingsFixtures.anthropic(models = models, roles = roles)),
            )
            val onGateway =
                SettingsFixtures.anthropic(
                    SettingsFixtures.gateway,
                    models,
                    roles.mapValues { (_, binding) -> binding.copy(provider = SettingsFixtures.gateway.id) },
                )
            assertNull("a gateway gets no compaction", problemOf(onGateway))
        }
    }

    @Test
    fun anUnknownPresetIsRefused() {
        val unknown = profile.copy(preset = "no-such-preset")
        assertEquals(SettingsProblemKind.UNKNOWN_PRESET, problemOf(settings(listOf(provider(profile = unknown))))?.kind)
    }

    @Test
    fun optionsThatDoNotFitTheRouteAreRefused() {
        // A preset route declares its formats itself; recovering one it does not allow is refused too.
        val declares = WireOptions(chat = ChatQuirks(leakedCallFormats = setOf(LeakedCallFormat.DSML)))
        val recovers = WireOptions(chat = ChatQuirks(recoverLeakedCalls = setOf(LeakedCallFormat.TOOL_CALL_TAG)))
        for (wire in listOf(declares, recovers)) {
            assertEquals(
                SettingsProblem(SettingsProblemKind.OPTIONS_DO_NOT_FIT, "providers[0]"),
                problemOf(settings(listOf(provider(wire = wire)))),
            )
        }
        val allowed =
            WireOptions(chat = ChatQuirks(parallelToolCalls = false, recoverLeakedCalls = setOf(LeakedCallFormat.DSML)))
        assertNull(problemOf(settings(listOf(provider(wire = allowed)))))
    }

    @Test
    fun theMainRoleIsRequiredAndMustNameAConfiguredModel() {
        assertEquals(
            SettingsProblem(SettingsProblemKind.NO_MAIN_MODEL, "roles"),
            problemOf(settings(roles = emptyMap())),
        )
        assertEquals(
            SettingsProblem(SettingsProblemKind.UNKNOWN_MODEL, "roles.MAIN"),
            problemOf(settings(roles = mapOf(ModelRole.MAIN to RoleBinding(DEEPSEEK, ModelId("gone"))))),
        )
        assertEquals(
            SettingsProblem(SettingsProblemKind.UNKNOWN_MODEL, "roles.LIGHT"),
            problemOf(
                settings(
                    roles =
                        mapOf(
                            ModelRole.MAIN to RoleBinding(DEEPSEEK, MAIN),
                            ModelRole.LIGHT to RoleBinding(ProviderId("elsewhere"), SMALL),
                        ),
                ),
            ),
        )
    }

    @Test
    fun theMainModelMustHaveCalledATool() {
        for (capabilities in listOf(verified.copy(tools = false), verified.copy(verified = emptySet()))) {
            val stored = provider(models = listOf(StoredModel(MAIN, capabilities)))
            assertEquals(
                SettingsProblem(SettingsProblemKind.MAIN_WITHOUT_TOOLS, "roles.MAIN"),
                problemOf(settings(listOf(stored))),
            )
        }
    }

    @Test
    fun theMainModelsContextWindowMustBeOneTheLoopTakes() {
        fun mainWithWindow(tokens: Int) =
            settings(listOf(provider(models = listOf(StoredModel(MAIN, verified.copy(contextTokens = tokens))))))
        assertEquals(
            SettingsProblem(SettingsProblemKind.MAIN_CONTEXT_TOO_SMALL, "roles.MAIN"),
            problemOf(mainWithWindow(MIN_CONTEXT_TOKENS - 1)),
        )
        assertNull(problemOf(mainWithWindow(MIN_CONTEXT_TOKENS)))
        val smallLight =
            settings(
                listOf(
                    provider(
                        models =
                            listOf(
                                StoredModel(MAIN, verified),
                                StoredModel(SMALL, verified.copy(contextTokens = 1)),
                            ),
                    ),
                ),
                mapOf(ModelRole.MAIN to RoleBinding(DEEPSEEK, MAIN), ModelRole.LIGHT to RoleBinding(DEEPSEEK, SMALL)),
            )
        assertNull("only the main model's window drives the loop", problemOf(smallLight))
    }

    @Test
    fun theVisionModelMustAcceptImages() {
        val roles =
            mapOf(
                ModelRole.MAIN to RoleBinding(DEEPSEEK, MAIN),
                ModelRole.VISION to RoleBinding(DEEPSEEK, SMALL),
            )
        assertEquals(
            SettingsProblem(SettingsProblemKind.VISION_WITHOUT_IMAGES, "roles.VISION"),
            problemOf(settings(roles = roles)),
        )
    }

    @Test
    fun brokenJsonKeepsOnlyThePathAndOffsetNotTheInput() {
        val secretLooking = "sk-test-not-a-real-key"
        val wrongType = text(settings()).replace("\"version\":1", "\"version\":\"$secretLooking\"")
        val broken = ModelSettingsFile.parse(wrongType) as SettingsLoad.Broken
        assertEquals(SettingsProblemKind.MALFORMED, broken.problem.kind)
        assertFalse(broken.problem.toString().contains(secretLooking))
        assertTrue(broken.problem.where!!.contains("offset"))
        val notJson = ModelSettingsFile.parse("{\"providers\": [ $secretLooking") as SettingsLoad.Broken
        assertEquals(SettingsProblemKind.MALFORMED, notJson.problem.kind)
        assertFalse(notJson.problem.toString().contains(secretLooking))
        val missing = ModelSettingsFile.parse("{\"version\":1,\"providers\":[]}") as SettingsLoad.Broken
        assertEquals(SettingsProblemKind.MALFORMED, missing.problem.kind)
        val unknownKey =
            ModelSettingsFile.parse(
                text(settings()).replaceFirst("{", "{\"$secretLooking\":1,"),
            ) as SettingsLoad.Broken
        assertEquals(SettingsProblemKind.MALFORMED, unknownKey.problem.kind)
        assertFalse(unknownKey.problem.toString().contains(secretLooking))
    }

    @Test
    fun aValueThatFailsItsOwnValidationIsRefusedWithoutItsMessage() {
        // Plain http to a public host: the profile refuses it while decoding.
        val public = text(settings()).replace("https://api.deepseek.com", "http://api.deepseek.com")
        val problem = (ModelSettingsFile.parse(public) as SettingsLoad.Broken).problem
        assertEquals(SettingsProblemKind.INVALID_VALUE, problem.kind)
        assertEquals("\$.providers[0].profile", problem.where)
    }

    @Test
    fun addressesAndHeaderValuesTheHttpClientRefusesAreRefusedOnLoad() {
        val stored = text(settings())
        val texts =
            listOf(":0", ":65536", ":99999").associateWith {
                stored.replace("https://api.deepseek.com", "https://api.deepseek.com$it")
            } + ("caf\u00e9" to stored.replaceFirst("\"headers\":{}", "\"headers\":{\"X-Note\":\"caf\u00e9\"}"))
        assertTrue(texts.values.all { it != stored })
        val problems = texts.mapValues { (ModelSettingsFile.parse(it.value) as? SettingsLoad.Broken)?.problem }
        assertEquals(
            texts.mapValues { SettingsProblem(SettingsProblemKind.INVALID_VALUE, "\$.providers[0].profile") },
            problems,
        )
    }
}
