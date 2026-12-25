package dev.phoneagent.app.signin

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.PhoneAgentApplication
import dev.phoneagent.app.browser.BrowserPages
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.ModelAdapters
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.CallbackText
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PageOpener
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.model.chatgpt.SignInRuns
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.PlanOutcome
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.app.service.AppFront
import dev.phoneagent.app.service.FrontState
import dev.phoneagent.app.task.AppTaskLauncher
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.ui.settings.PlanPage
import dev.phoneagent.app.ui.settings.PlanViewModel
import dev.phoneagent.app.ui.settings.PlanWork
import dev.phoneagent.core.agent.LoopEvent
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.openAiAdaptersTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A ChatGPT sign-in from the first failed attempt to its deletion, with a task in between: what
 * signs the user in or tells who they are is in no log, no session, no settings, nothing the screen
 * is given and nothing a model reads, also where a browser's or a server's failure quotes it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SignInLeakTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val issuer = LocalIssuer()
    private val openAi =
        FakeProvider().apply {
            listing = CATALOG
            quoting = true
        }
    private val main = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val cipher = SoftwareCipher()
    private val services by lazy {
        ModelServices(
            lazy { app.filesDir },
            lazy { app.noBackupFilesDir },
            cipher,
            ProviderChecks(openAi = { openAiAdaptersTo(openAi.baseUrl.removeSuffix("/v1"), it).probe() }),
            chatGpt = issuer.builder,
            adaptersOn = {
                ModelAdapters(openAiAdaptersTo(openAi.baseUrl.removeSuffix("/v1"), it), AnthropicAdapters(it))
            },
        )
    }

    /** What the user does with each address, once the browser has it. */
    private var user: (String) -> Unit = issuer::approve
    private val opened = CopyOnWriteArrayList<String>()
    private val front = MutableStateFlow(FrontState(inFront = true))
    private val runs by lazy {
        val browser = frontOpener(AppFront.of(app), BrowserPages(app))
        SignInRuns(
            scope,
            services.chatGptSignIns,
            hold = { AutoCloseable {} },
            opener =
                PageOpener { url, started ->
                    opened += url
                    browser.open(url, started).also {
                        assertEquals(OpenResult.OPENED, it)
                        front.value = FrontState(inFront = true, pauses = front.value.pauses + 1)
                        user(url)
                    }
                },
            front = front,
            callback = { CallbackText("PhoneAgent", "Go back to the app") },
        )
    }
    private val model by lazy { PlanViewModel(services, runs, services::endSignIn) { OpenResult.OPENED } }

    /** Everything the screen was given, as it would be printed: a page prints without the account's address. */
    private val shown = CopyOnWriteArrayList<String>()

    @Before
    fun start() {
        Dispatchers.setMain(main)
        val packages = shadowOf(app.packageManager)
        val component = ComponentName(BROWSER, "$BROWSER.Browser")
        packages.addActivityIfNotPresent(component).exported = true
        val links =
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("http")
                addDataScheme("https")
            }
        packages.addIntentFilterForActivity(component, links)
        buildActivity(Activity::class.java).setup()
        scope.launch { model.page.collect { shown += "$it" } }
    }

    @After
    fun stop() {
        // Nothing may still use the main dispatcher as it is taken away.
        runBlocking {
            for (used in listOf(model.viewModelScope, scope)) checkNotNull(used.coroutineContext[Job]).cancelAndJoin()
        }
        Dispatchers.resetMain()
        openAi.close()
        issuer.close()
    }

    private fun shows(what: (PlanPage) -> Boolean): PlanPage {
        val page = runBlocking { withTimeoutOrNull(30.seconds) { model.page.first { !it.busy && what(it) } } }
        assertNotNull("the page stays at ${model.page.value}", page)
        return checkNotNull(page)
    }

    private fun signIn(
        expected: SignInEnd,
        again: Boolean = false,
        user: (String) -> Unit = issuer::approve,
    ) {
        this.user = user
        model.signIn(
            model.page.value.signIns
                ?.singleOrNull()
                .takeIf { again },
        )
        assertEquals(expected, (shows { it.run is SignInRun.Ended }.run as SignInRun.Ended).end)
    }

    private fun failingAttempts() {
        signIn(SignInEnd.FAILED) { error("cannot open $it") }
        signIn(SignInEnd.DENIED, user = issuer::deny)
        cipher.refuseSeal = true
        signIn(SignInEnd.SAVE_FAILED)
        cipher.refuseSeal = false
    }

    private fun modelSaved() {
        val ref = checkNotNull(shows { !it.signIns.isNullOrEmpty() }.signIns).single().ref
        openAi.listingStatus = 503
        model.listModels(ref)
        shows { it.work is PlanWork.NoModels }
        openAi.listingStatus = 200
        model.listModels(ref)
        model.choose(checkNotNull(shows { it.choice != null }.choice).models.first())
        openAi.trialStatus = 400
        model.testAndSave()
        assertTrue((shows { it.work is PlanWork.Tested }.work as PlanWork.Tested).outcome is PlanOutcome.Failed)
        openAi.trialStatus = 200
        model.testAndSave()
        shows { (it.work as? PlanWork.Tested)?.outcome is PlanOutcome.Saved }
    }

    private suspend fun TaskRuntime.turn(): TurnEndReason =
        coroutineScope {
            val turn =
                async(start = CoroutineStart.UNDISPATCHED) {
                    events
                        .filterIsInstance<LoopEvent.Recorded>()
                        .map { it.record.event }
                        .filterIsInstance<TurnEnded>()
                        .first()
                }
            followup(UserInput(listOf(Part.Text(COMMAND))))
            withTimeout(30.seconds) { turn.await() }.reason
        }

    /** A turn the server fails, one for which the token is renewed, and one that has the renewed one refused too. */
    private fun aTask() =
        runBlocking {
            val job = SupervisorJob()
            val task = AppTaskLauncher(app, services).start(CoroutineScope(job), TaskOptions(planned = false))
            openAi.trialBody = REPLY
            openAi.trialStatus = 400
            task.runtime.turn()
            openAi.trialStatus = 200
            openAi.refusedTokens = setOf(tokensSent().last())
            assertEquals(TurnEndReason.COMPLETED, task.runtime.turn())
            openAi.trialStatus = 401
            task.runtime.turn()
            job.cancelAndJoin()
            task.session.close()
        }

    private fun tokensSent() = openAi.requests.mapNotNull { it.authorization?.removePrefix("Bearer ") }

    /** The values of [name] in what was sent to the sign-in service. */
    private fun sent(name: String): List<String> {
        val addresses = opened.map { it.toHttpUrl() }
        val forms = issuer.requests.map { "http://form.example.test/?${it.substringAfter(' ', "")}".toHttpUrl() }
        return (addresses + forms).mapNotNull { it.queryParameter(name) }.distinct()
    }

    private fun secrets(): Map<String, List<String>> =
        SECRET_PARAMETERS.associateWith(::sent) +
            ("access token" to tokensSent().distinct()) +
            ("authorization address" to listOf("/authorize?")) +
            ("email" to listOf("someone@example.test"))

    private fun logs() =
        ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString()}" }

    /** Every file of the app but the one that is there to keep the host id, sealed records included. */
    private fun files() =
        File(app.applicationInfo.dataDir)
            .walk()
            .filter { it.isFile && it != File(app.noBackupFilesDir, "chatgpt-host-id") }
            .joinToString("\n") { it.path + "\n" + it.readText(Charsets.ISO_8859_1) }

    @Test
    fun nothingOfASignInIsLoggedKeptInTheOpenShownOrGivenToAModel() {
        val files = mutableListOf<String>()
        failingAttempts()
        signIn(SignInEnd.SIGNED_IN)
        modelSaved()
        aTask()
        signIn(SignInEnd.SIGNED_IN, again = true)
        files += files()
        model.end(checkNotNull(model.page.value.signIns).single(), delete = false)
        shows { it.work is PlanWork.Ended }
        model.end(checkNotNull(model.page.value.signIns).single(), delete = true)
        shows { it.signIns?.isEmpty() == true }
        files += files()

        val outlets =
            mapOf(
                "logs" to logs(),
                "files" to files.joinToString("\n"),
                "model" to openAi.bodies.joinToString("\n"),
                "screen" to shown.joinToString("\n"),
            )
        // Each outlet is really looked at.
        val seen = mapOf("logs" to "sign-in failed (", "files" to COMMAND, "model" to COMMAND, "screen" to "Test Plan")
        val unseen = seen.filter { (outlet, text) -> text !in outlets.getValue(outlet) }.keys
        assertEquals("not looked at", emptySet<String>(), unseen)

        val secrets = secrets()
        assertEquals("secrets not met", emptySet<String>(), secrets.filterValues { it.isEmpty() }.keys)
        val leaks =
            outlets.flatMap { (outlet, text) ->
                secrets.filterValues { values -> values.any { it in text } }.keys.map { "$it in $outlet" }
            }
        assertEquals(emptyList<String>(), leaks)
    }

    private companion object {
        const val BROWSER = "com.example.browser"
        const val COMMAND = "say hello to the test"

        /** What a sign-in sends that nobody else may learn, by its name in the addresses and forms. */
        val SECRET_PARAMETERS =
            listOf(
                "state",
                "nonce",
                "code_challenge",
                "ext_agent_host_id",
                "id_token_hint",
                "code",
                "code_verifier",
                "refresh_token",
                "token",
            )
        const val CATALOG =
            """{"models":[{"slug":"test-plan-model","display_name":"Test Plan","visibility":"list"}]}"""
        const val REPLY =
            """data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant",""" +
                """"content":[{"type":"output_text","text":"hello"}]}}""" + "\n\n" +
                """data: {"type":"response.completed","response":{"status":"completed"}}""" + "\n\n"
    }
}
