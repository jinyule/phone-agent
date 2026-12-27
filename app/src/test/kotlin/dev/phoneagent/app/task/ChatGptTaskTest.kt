package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelAdapters
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PLAN_MODEL
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.planSettings
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.SessionState
import dev.phoneagent.core.model.chatgpt.SignInResult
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
import org.junit.Assert.assertNotNull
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
    private val keyCipher = SoftwareCipher()
    private val recordCipher = SoftwareCipher()
    private val services by lazy {
        ModelServices(
            lazy { context.filesDir },
            lazy { context.noBackupFilesDir },
            keyCipher,
            vaultCipher = recordCipher,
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

    private suspend fun signIn() {
        val page = services.chatGptSignIns.chatGpt().newRegistration(PLAN_REF)
        val outcome = page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent"))
        assertEquals(SignInResult.SIGNED_IN, outcome.result)
    }

    /** Starts a task of the app with the plan's settings, and gives [use] its main model and session. */
    private fun withTask(use: suspend (ChatModel, TaskSession) -> Unit) =
        runBlocking {
            withTimeout(60.seconds) {
                File(context.filesDir, ModelSettingsFile.NAME)
                    .writeText(Json.encodeToString(serializer<ModelSettings>(), planSettings()))
                signIn()
                var main: ChatModel? = null
                val job = SupervisorJob()
                val task =
                    AppTaskLauncher(
                        context,
                        services,
                        assembler = { model, config -> assemble(model, config).also { main = model } },
                    ).start(CoroutineScope(job), TaskOptions())
                openAi.trialBody = REPLY
                use(checkNotNull(main), task.session)
                job.cancelAndJoin()
            }
        }

    /** What one request of [model] failed with, `null` when it was answered. */
    private suspend fun failureOf(model: ChatModel): ModelError? {
        val request =
            ChatRequest(
                system = emptyList(),
                tools = emptyList(),
                messages = listOf(Message(Role.USER, listOf(Part.Text("hello")))),
                wire = model.prepare(null).wire,
            )
        return try {
            model.complete(request) {}
            null
        } catch (refused: ModelError) {
            refused
        }
    }

    @Test
    fun itsRequestsCarryTheSignInsToken() =
        withTask { model, session ->
            assertEquals("what signing out looks for", PLAN_REF, session.signIn)
            assertNull(failureOf(model))
            assertEquals(
                listOf(FakeProvider.Seen("POST", "/v1/responses", "Bearer test-access-1", PLAN_MODEL.value)),
                openAi.requests.toList(),
            )
            assertTrue("never in a backup", File(context.noBackupFilesDir, "chatgpt-host-id").isFile)
            assertEquals("sealed under the records' own key", 0, keyCipher.seals)
            assertTrue("sealed under the records' own key", recordCipher.seals > 0)
        }

    /** The task renews and stops with the one sign-in the rest of the app uses. */
    @Test
    fun whatTheAppLearnsOfTheSignInHoldsForTheTasksNextRequest() =
        withTask { model, _ ->
            assertNull(failureOf(model))
            services.chatGptSignIns.sessions().refused(PLAN_REF, SecretValue("test-access-1"))
            assertNull(failureOf(model))
            services.chatGptSignIns.signOut(PLAN_REF)
            assertNotNull("signed out", failureOf(model))
            assertEquals(
                listOf("Bearer test-access-1", "Bearer test-access-2"),
                openAi.requests.map { it.authorization },
            )
        }

    @Test
    fun theAppsOwnServicesHaveNoSignInAtFirst() =
        runBlocking {
            val sessions = ModelServices.of(context).chatGptSignIns.sessions()
            assertEquals(SessionState.MISSING, sessions.status(PLAN_REF).state)
        }

    private companion object {
        const val REPLY =
            """data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant",""" +
                """"content":[{"type":"output_text","text":"hello"}]}}""" + "\n\n" +
                """data: {"type":"response.completed","response":{"status":"completed"}}""" + "\n\n"
    }
}
