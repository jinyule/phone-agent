package dev.phoneagent.app.model

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.CredentialStore
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.SettingsFixtures.DEEPSEEK
import dev.phoneagent.app.model.settings.SettingsFixtures.MAIN
import dev.phoneagent.app.model.settings.SettingsFixtures.SEEING
import dev.phoneagent.app.model.settings.SettingsFixtures.SMALL
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ContextEditPolicy
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.model.openai.ChatQuirks
import dev.phoneagent.core.model.openai.OpenAiAdapters
import dev.phoneagent.core.model.openai.WireOptions
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RoleModelsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val adapters = ModelAdapters(OpenAiAdapters(NO_CREDENTIAL), AnthropicAdapters(NO_CREDENTIAL))
    private val blobs = BlobSource { throw IOException("no images here") }

    @Test
    fun lightAndVisionFollowTheMainModelUnlessNamed() {
        val follows = RoleModels(SettingsFixtures.settings(), adapters)
        for (role in ModelRole.entries) assertEquals(MAIN, follows.target(role).model.id)
        val own =
            RoleModels(
                SettingsFixtures.settings(
                    roles =
                        mapOf(
                            ModelRole.MAIN to RoleBinding(DEEPSEEK, MAIN),
                            ModelRole.LIGHT to RoleBinding(DEEPSEEK, SMALL),
                            ModelRole.VISION to RoleBinding(DEEPSEEK, SEEING),
                        ),
                ),
                adapters,
            )
        assertEquals(
            listOf(MAIN, SMALL, SEEING),
            listOf(ModelRole.MAIN, ModelRole.LIGHT, ModelRole.VISION).map {
                own.target(it).model.id
            },
        )
    }

    @Test
    fun modelsUseTheSavedCapabilitiesAndOptions() {
        val wire = WireOptions(chat = ChatQuirks(parallelToolCalls = false, streamUsage = false))
        val settings = SettingsFixtures.settings(providers = listOf(SettingsFixtures.provider(wire = wire)))
        val model = RoleModels(settings, adapters).model(ModelRole.MAIN, blobs)
        assertEquals(MAIN, model.info.model)
        assertEquals(DEEPSEEK, model.info.provider)
        assertEquals(SettingsFixtures.verified, model.info.capabilities)
        assertEquals(false, model.prepare(null).wire.streamOptions)
        val defaults = RoleModels(SettingsFixtures.settings(), adapters).model(ModelRole.MAIN, blobs).prepare(null).wire
        assertEquals(true, defaults.streamOptions)
    }

    @Test
    fun aSnapshotIsKeptWhenTheSettingsChangeLater() {
        val models = mutableListOf(StoredModel(MAIN, SettingsFixtures.verified))
        val provider = SettingsFixtures.provider(models = models)
        val roles = RoleModels(SettingsFixtures.settings(providers = listOf(provider)), adapters)
        models[0] = StoredModel(MAIN, SettingsFixtures.verified.copy(contextTokens = 1))
        assertEquals(SettingsFixtures.verified, roles.model(ModelRole.MAIN, blobs).info.capabilities)
    }

    @Test
    fun anthropicModelsAreMadeByItsAdapterWithTheRecommendedSettingsOfTheirEndpoint() {
        for (profile in listOf(SettingsFixtures.claude, SettingsFixtures.gateway)) {
            val roles =
                mapOf(
                    ModelRole.MAIN to RoleBinding(profile.id, SettingsFixtures.OPUS),
                    ModelRole.LIGHT to RoleBinding(profile.id, SettingsFixtures.HAIKU),
                )
            val models = RoleModels(SettingsFixtures.anthropic(profile, roles = roles), adapters)
            val bound = listOf(ModelRole.MAIN to SettingsFixtures.OPUS, ModelRole.LIGHT to SettingsFixtures.HAIKU)
            for ((role, id) in bound) {
                val model = models.model(role, blobs)
                assertEquals(ModelProtocol.ANTHROPIC_MESSAGES, model.info.protocol)
                assertEquals(id, model.info.model)
                val expected = AnthropicSettings.defaultsFor(profile, id)
                val prepared = model.prepare(null)
                assertEquals(expected.serverContext ?: ContextEditPolicy.ClientSide, prepared.contextEdits)
                assertEquals(
                    AnthropicAdapters(NO_CREDENTIAL)
                        .model(profile, id, model.info.capabilities, blobs, expected)
                        .prepare(null)
                        .wire,
                    prepared.wire,
                )
            }
        }
        val official = RoleModels(SettingsFixtures.anthropic(), adapters).model(ModelRole.MAIN, blobs).prepare(null)
        assertEquals(true, official.contextEdits is ContextEditPolicy.ServerSide)
    }

    @Test
    fun anAnthropicModelSendsToMessagesWithTheStoredKey() {
        val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        try {
            val store = CredentialStore(temp.newFolder(), SoftwareCipher())
            store.put(SettingsFixtures.CLAUDE_REF, FAKE_KEY)
            val profile =
                SettingsFixtures.gateway.copy(
                    baseUrl = "http://127.0.0.1:${server.port}",
                    credential = Credential.ApiKey(SettingsFixtures.CLAUDE_REF),
                )
            server.enqueue(
                MockResponse
                    .Builder()
                    .setHeader("Content-Type", "text/event-stream")
                    .body(TEXT_REPLY)
                    .build(),
            )
            val model =
                RoleModels(
                    SettingsFixtures.anthropic(profile),
                    ModelAdapters(store),
                ).model(ModelRole.MAIN, blobs)
            val prepared = model.prepare(null)
            val request =
                ChatRequest(
                    system = listOf(PromptBlock("test", "Answer briefly.")),
                    tools = emptyList(),
                    messages = listOf(Message(Role.USER, listOf(Part.Text("ping")))),
                    wire = prepared.wire,
                    cache = CacheLayout.NONE,
                    contextEdits = prepared.contextEdits,
                )
            runBlocking { model.complete(request) {} }
            val sent = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "no request" }
            assertEquals("/v1/messages", sent.url.encodedPath)
            assertEquals("the stored key is sent (value not shown)", true, sent.headers["x-api-key"] == FAKE_KEY)
        } finally {
            server.close()
        }
    }

    @Test
    fun settingsThatWouldNotLoadAreRefused() {
        assertThrows(IllegalArgumentException::class.java) {
            RoleModels(SettingsFixtures.settings(roles = emptyMap()), adapters)
        }
    }

    private companion object {
        const val FAKE_KEY = "sk-test-not-a-real-key"

        /** An Anthropic Messages stream answering "pong", `end_turn`. */
        val TEXT_REPLY: String =
            listOf(
                "message_start" to
                    """{"type":"message_start","message":{"id":"msg_1","model":"claude-opus-5-5","content":[]}}""",
                "content_block_start" to
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                "content_block_delta" to
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"pong"}}""",
                "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
                "message_stop" to """{"type":"message_stop"}""",
            ).joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" }
    }
}

/** A resolver for profiles without a credential: it hands out nothing, and nothing it gave is refused. */
private val NO_CREDENTIAL =
    object : CredentialResolver {
        override suspend fun secret(
            credential: Credential,
            rejected: SecretValue?,
        ): SecretValue? = null

        override suspend fun refused(
            credential: Credential,
            value: SecretValue,
        ) = Unit
    }
