package dev.phoneagent.app.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.app.model.setup.AnthropicCheck
import dev.phoneagent.app.model.setup.FakeAnthropicProvider
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicProbeStep
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.model.anthropic.AnthropicWindowBelowFloor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/** The debug injection sets up Anthropic Messages: a gateway by its protocol, the Claude API by its preset. */
@RunWith(AndroidJUnit4::class)
class DebugAnthropicConfigTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val gateway = FakeAnthropicProvider()

    @After
    fun stop() {
        gateway.close()
    }

    private fun services(checks: ProviderChecks = ProviderChecks()) =
        ModelServices(temp.newFolder(), temp.newFolder(), SoftwareCipher(), checks = checks)

    /** Submits [text] to a config on [services]; the status never repeats the key. */
    private fun submit(
        services: ModelServices,
        text: String,
    ): JsonObject {
        val config = DebugModelConfig(services, DebugRetries(File(temp.newFolder(), "retries")))
        runBlocking { config.submit(text.toByteArray())?.join() }
        val status = config.status()
        assertFalse(status, status.contains(KEY))
        return Json.parseToJsonElement(status).jsonObject
    }

    private fun ModelServices.saved(): StoredProvider =
        checkNotNull((state.value as SettingsState.Ready).settings).providers.single()

    @Test
    fun aGatewayIsSetUpByItsProtocolAndCheckedWithCoresProbe() {
        val services = services()
        val status =
            submit(
                services,
                """{"baseUrl":"${gateway.baseUrl}","protocol":"ANTHROPIC_MESSAGES","auth":"api_key",""" +
                    """"apiKey":"$KEY","models":{"main":"gateway-main"}}""",
            )
        assertEquals("passed", status["state"]?.jsonPrimitive?.content)
        val saved = services.saved()
        assertEquals(ModelProtocol.ANTHROPIC_MESSAGES, saved.profile.protocol)
        assertNull(saved.wire)
        assertEquals(listOf("GET /v1/models", "POST /v1/messages"), gateway.requests.map { "${it.method} ${it.path}" })
        assertTrue(gateway.requests.all { it.apiKey == KEY })
    }

    @Test
    fun aListedWindowBelowTheFloorFailsWithBothNumbers() {
        gateway.listing = """{"data":[{"id":"gateway-main","max_input_tokens":1}],"has_more":false}"""
        val status =
            submit(
                services(),
                """{"baseUrl":"${gateway.baseUrl}","protocol":"ANTHROPIC_MESSAGES","auth":"api_key",""" +
                    """"apiKey":"$KEY","models":{"main":"gateway-main"}}""",
            )
        assertEquals("failed", status["state"]?.jsonPrimitive?.content)
        val model = checkNotNull(status["models"]).jsonArray.single().jsonObject
        assertEquals(
            """[{"step":"LIST_MODELS","state":"FAILED"},{"step":"TOOL_CALL","state":"NOT_RUN"}]""",
            model["steps"].toString(),
        )
        assertEquals("""{"listed":1,"floor":$MIN_CONTEXT_TOKENS}""", model["window"].toString())
        assertEquals(listOf("GET /v1/models"), gateway.requests.map { "${it.method} ${it.path}" })
    }

    @Test
    fun aWindowNumberCoreLeftOutIsLeftOutOfTheStatus() {
        // Core leaves out a number whose decimal text holds the key: here the floor.
        val shown = "the listing gives claude-opus-5-5 a context window below the smallest it is run with"
        val claude =
            AnthropicCheck { _, model, _, _ ->
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.LIST_MODELS,
                    null,
                    shown,
                    window = AnthropicWindowBelowFloor(model, 1, null),
                )
            }
        val status =
            submit(
                services(ProviderChecks(anthropic = { claude })),
                """{"preset":"anthropic","auth":"api_key","apiKey":"$KEY","models":{"main":"claude-opus-5-5"}}""",
            )
        val model = checkNotNull(status["models"]).jsonArray.single().jsonObject
        assertEquals(
            listOf("""{"listed":1}""", shown),
            listOf(model["window"].toString(), model["message"]?.jsonPrimitive?.content),
        )
    }

    @Test
    fun aKeyRepeatedInTheModelFieldIsRefusedBeforeAnyRequestAndNoFileHoldsIt() {
        val files = temp.newFolder()
        val keys = temp.newFolder()
        val status =
            submit(
                ModelServices(files, keys, SoftwareCipher()),
                """{"baseUrl":"${gateway.baseUrl}","protocol":"ANTHROPIC_MESSAGES","auth":"api_key",""" +
                    """"apiKey":"$KEY","models":{"main":"model-$KEY"}}""",
            )
        assertEquals("invalid", status["state"]?.jsonPrimitive?.content)
        assertEquals(listOf("KEY_IN_OTHER_FIELD"), status["problems"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertEquals(0, gateway.requests.size)
        val holding =
            (files.walk() + keys.walk()).filter {
                it.isFile &&
                    KEY in String(it.readBytes(), Charsets.ISO_8859_1)
            }
        assertEquals(emptyList<String>(), holding.map { it.name }.toList())
    }

    @Test
    fun theAnthropicPresetSetsUpTheClaudeApi() {
        val checked = mutableListOf<Pair<ProviderProfile, ModelId>>()
        val claude =
            AnthropicCheck { profile, model, capabilities, _ ->
                checked += profile to model
                AnthropicProbeResult.Passed(
                    models = null,
                    capabilities = capabilities.copy(verified = setOf(VerifiedCapability.TOOL_CALL)),
                    candidateListed = null,
                    settings = AnthropicSettings.defaultsFor(profile, model),
                )
            }
        val services = services(ProviderChecks(anthropic = { claude }))
        val status =
            submit(
                services,
                """{"preset":"anthropic","auth":"api_key","apiKey":"$KEY",""" +
                    """"models":{"main":"claude-opus-5-5","light":"claude-haiku-5-5"}}""",
            )
        assertEquals("passed", status["state"]?.jsonPrimitive?.content)
        val profile = services.saved().profile
        assertEquals(AnthropicPresets.ID, profile.preset)
        assertEquals(AnthropicPresets.OFFICIAL_BASE_URL, profile.baseUrl)
        assertEquals(ModelProtocol.ANTHROPIC_MESSAGES, profile.protocol)
        assertEquals(
            listOf(profile to AnthropicPresets.MAIN_MODEL, profile to AnthropicPresets.LIGHT_MODEL),
            checked,
        )
        assertEquals(emptyList<FakeAnthropicProvider.Seen>(), gateway.requests)
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"
    }
}
