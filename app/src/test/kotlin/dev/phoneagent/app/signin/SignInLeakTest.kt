package dev.phoneagent.app.signin

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.PhoneAgentApplication
import dev.phoneagent.app.R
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
import dev.phoneagent.app.ui.settings.PlanSection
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A ChatGPT sign-in from the first failed attempt to its deletion, with a task in between: what
 * signs the user in or tells who they are is not in the log or the process's output, in no file of
 * the app (sessions, settings, caches, preferences, the external directories) but the one that keeps
 * the host id, not in what the ChatGPT part of the settings shows, tells a screen reader or keeps for
 * a new activity, not in how its state prints, and in nothing a model reads; also where a browser's
 * or a server's failure quotes it. Only the account's address may be shown, and nowhere else.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SignInLeakTest {
    @get:Rule
    val compose = createComposeRule()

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

    /** Every page the screen was given. */
    private val pages = CopyOnWriteArrayList<PlanPage>()

    /** Where files of the app can be, by outlet. */
    private val directories by lazy {
        mapOf(
            "files" to File(app.applicationInfo.dataDir),
            "external files" to checkNotNull(app.getExternalFilesDir(null)),
            "external cache" to checkNotNull(app.externalCacheDir),
        )
    }
    private val printed = System.out to System.err
    private val output = ByteArrayOutputStream()
    private val errors = ByteArrayOutputStream()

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
        scope.launch { model.page.collect { pages += it } }
        // Each is empty otherwise: that these are found says that it is looked at.
        for ((outlet, directory) in directories - "files") File(directory, "looked-at.txt").writeText(mark(outlet))
        System.setOut(PrintStream(output, true))
        System.setErr(PrintStream(errors, true))
        System.out.append(mark("output")).flush()
        System.err.append(mark("errors")).flush()
    }

    @After
    fun stop() {
        System.setOut(printed.first)
        System.setErr(printed.second)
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

    /** The accounts' addresses in the ID tokens issued, as far as the page listed them. */
    private fun emails(): List<String> {
        val listed = pages.flatMap { it.signIns.orEmpty() }.map { it.email }
        return issuer.issued
            .mapNotNull { emailIn(it.id) }
            .distinct()
            .filter { it in listed }
    }

    /** What must stay secret, by name; one with no value was not met. */
    private fun secrets(): Map<String, List<String>> =
        SECRET_PARAMETERS.associateWith(::sent) +
            mapOf(
                "access token" to (issuer.issued.map { it.access } + tokensSent()).distinct(),
                "issued refresh token" to issuer.issued.map { it.refresh },
                "ID token" to issuer.issued.map { it.id },
                "authorization address" to listOf(AUTHORIZE).filter { page -> opened.any { page in it } },
                EMAIL to emails(),
            )

    private fun logs() =
        ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString()}" }

    /** Every file of the app by outlet, but the one that is there to keep the host id, sealed records included. */
    private fun files(): Map<String, String> =
        directories.mapValues { (_, directory) ->
            directory
                .walk()
                .filter { it.isFile && it != File(app.noBackupFilesDir, "chatgpt-host-id") }
                .joinToString("\n") { it.path + "\n" + it.readText(Charsets.ISO_8859_1) }
        }

    /** What the real ChatGPT part of the settings shows and keeps for each of [pages], and as it asks to delete. */
    private fun screen(): Map<String, String> {
        var page by mutableStateOf(PlanPage())
        val saving = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides saving) {
                rememberSaveable { mutableStateOf(mark("saved state")) }
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PlanSection(page, model) } }
            }
        }
        val shown = mutableSetOf<String>()
        val kept = mutableSetOf<String>()

        fun look() {
            compose.waitForIdle()
            val nodes = compose.onAllNodes(SemanticsMatcher("anything") { true }, useUnmergedTree = true)
            // Its texts, descriptions and whatever else a node tells.
            for (node in nodes.fetchSemanticsNodes()) shown += node.config.joinToString { "${it.key.name}=${it.value}" }
            kept += compose.runOnIdle { contentsOf(saving.performSave().values) }
        }
        val deletes = hasText(app.getString(R.string.plan_delete)).and(isEnabled())
        for (next in pages.distinct()) {
            page = next
            look()
            if (compose.onAllNodes(deletes).fetchSemanticsNodes().isNotEmpty()) {
                compose
                    .onAllNodes(deletes)
                    .onFirst()
                    .performScrollTo()
                    .performClick()
                look()
                compose.onNodeWithText(app.getString(R.string.plan_cancel)).performClick()
            }
        }
        return mapOf("screen" to shown.joinToString("\n"), "saved state" to kept.joinToString("\n"))
    }

    @Test
    fun nothingOfASignInIsLoggedKeptInTheOpenShownOrGivenToAModel() {
        val files = mutableListOf<Map<String, String>>()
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
        val screen = screen()
        files += files()

        val outlets =
            directories.keys.associateWith { outlet -> files.joinToString("\n") { it.getValue(outlet) } } +
                screen +
                mapOf(
                    "logs" to logs(),
                    "output" to output.toString(),
                    "errors" to errors.toString(),
                    "printed page" to pages.joinToString("\n"),
                    "model" to openAi.bodies.joinToString("\n"),
                )
        val seen =
            mapOf("logs" to "sign-in failed (", "files" to COMMAND, "model" to COMMAND) +
                mapOf("screen" to "Test Plan", "printed page" to "Test Plan")
        val unseen = outlets.filter { (outlet, text) -> (seen[outlet] ?: mark(outlet)) !in text }.keys
        val secrets = secrets()
        val unmet = secrets.filterValues { it.isEmpty() }.keys
        val leaks =
            outlets.flatMap { (outlet, text) ->
                val forbidden = if (outlet == "screen") secrets - EMAIL else secrets
                forbidden.filterValues { values -> values.any { it in text } }.keys.map { "$it in $outlet" }
            }
        // Nothing leaks, each outlet was really looked at, and there was each secret to look for.
        assertEquals(emptyList<String>(), leaks + unseen.map { "$it not looked at" } + unmet.map { "no $it met" })
    }

    private companion object {
        const val BROWSER = "com.example.browser"
        const val COMMAND = "say hello to the test"
        const val AUTHORIZE = "/authorize?"
        const val EMAIL = "email"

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

/** What stands in [outlet] to be found there. */
private fun mark(outlet: String) = "looked at the $outlet"

/** The account's address the ID token [id] names, `null` when it names none. */
private fun emailIn(id: String): String? {
    val claims = String(Base64.getUrlDecoder().decode(id.split('.')[1]), Charsets.UTF_8)
    return Json
        .parseToJsonElement(claims)
        .jsonObject
        .get("email")
        ?.jsonPrimitive
        ?.content
}

/** Every value in a saved state, also inside what holds others. */
private fun contentsOf(value: Any?): String =
    when (value) {
        is Map<*, *> -> {
            contentsOf(value.entries.flatMap { listOf(it.key, it.value) })
        }

        is Iterable<*> -> {
            value.joinToString("\n", transform = ::contentsOf)
        }

        is State<*> -> {
            contentsOf(value.value)
        }

        else -> {
            "$value"
        }
    }
