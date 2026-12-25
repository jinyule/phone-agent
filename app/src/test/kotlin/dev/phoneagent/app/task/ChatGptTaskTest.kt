package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelAdapters
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.SessionState
import dev.phoneagent.core.model.chatgpt.SignInResult
import dev.phoneagent.core.model.openai.ProviderPresets
import dev.phoneagent.core.testing.openAiAdaptersTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** A task whose main model is a ChatGPT plan's, signed in against a local issuer. */
@RunWith(AndroidJUnit4::class)
class ChatGptTaskTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val issuer = LocalIssuer()
    private val openAi = FakeProvider()
    private val services by lazy {
        ModelServices(
            lazy { context.filesDir },
            lazy { context.noBackupFilesDir },
            SoftwareCipher(),
            chatGpt = issuer.builder,
            adaptersOn = {
                ModelAdapters(openAiAdaptersTo(openAi.baseUrl.removeSuffix("/v1"), it), AnthropicAdapters(it))
            },
        )
    }

    @After
    fun close() {
        issuer.close()
        openAi.close()
    }

    private val plan: ModelSettings =
        ProviderPresets.CHATGPT.profile(CHATGPT, Credential.ChatGptPlan(REF)).let { profile ->
            SettingsFixtures.settings(
                providers =
                    listOf(
                        SettingsFixtures.provider(profile, listOf(StoredModel(MODEL, SettingsFixtures.verified))),
                    ),
                roles = mapOf(ModelRole.MAIN to RoleBinding(CHATGPT, MODEL)),
            )
        }

    @Test
    fun itsRequestsCarryTheSignInsToken() =
        runBlocking {
            withTimeout(60.seconds) {
                File(context.filesDir, ModelSettingsFile.NAME)
                    .writeText(Json.encodeToString(serializer<ModelSettings>(), plan))
                val page = services.chatGptSignIns.chatGpt().newRegistration(REF)
                val outcome = page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent"))
                assertEquals(SignInResult.SIGNED_IN, outcome.result)
                assertTrue("never in a backup", File(context.noBackupFilesDir, "chatgpt-host-id").isFile)
                var main: ChatModel? = null
                val job = SupervisorJob()
                AppTaskLauncher(
                    context,
                    services,
                    assembler = { model, config -> assemble(model, config).also { main = model } },
                ).start(CoroutineScope(job), TaskOptions())

                openAi.trialBody = REPLY
                val model = checkNotNull(main)
                val settings = model.prepare(null)
                val request =
                    ChatRequest(
                        system = emptyList(),
                        tools = emptyList(),
                        messages = listOf(Message(Role.USER, listOf(Part.Text("hello")))),
                        wire = settings.wire,
                    )
                val failure =
                    try {
                        model.complete(request) {}
                        null
                    } catch (refused: ModelError) {
                        refused
                    }
                job.cancelAndJoin()

                assertNull(failure)
                assertEquals(
                    listOf(FakeProvider.Seen("POST", "/v1/responses", "Bearer test-access-1", MODEL.value)),
                    openAi.requests.toList(),
                )
            }
        }

    @Test
    fun theAppsOwnServicesHaveNoSignInAtFirst() =
        runBlocking {
            val sessions = ModelServices.of(context).chatGptSignIns.sessions()
            assertEquals(SessionState.MISSING, sessions.status(REF).state)
        }

    private companion object {
        val CHATGPT = ProviderId("chatgpt")
        val REF = SecretRef("chatgpt/test-1")
        val MODEL = ModelId("test-plan-model")
        const val REPLY =
            """data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant",""" +
                """"content":[{"type":"output_text","text":"hello"}]}}""" + "\n\n" +
                """data: {"type":"response.completed","response":{"status":"completed"}}""" + "\n\n"
    }
}
