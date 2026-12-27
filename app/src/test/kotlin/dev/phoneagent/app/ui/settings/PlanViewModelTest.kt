package dev.phoneagent.app.ui.settings

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.CallbackText
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PLAN_MODEL
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.model.chatgpt.SignInRuns
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.PlanModel
import dev.phoneagent.app.model.setup.PlanOutcome
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.app.service.FrontState
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.testing.openAiAdaptersTo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog
import kotlin.time.Duration.Companion.seconds

/** The ChatGPT part of the settings from signing in to deleting, against a local sign-in and model service. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class PlanViewModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val openAi = FakeProvider().apply { listing = CATALOG }
    private val main = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val services by lazy {
        ModelServices(
            lazyOf(folder.newFolder()),
            lazyOf(folder.newFolder()),
            SoftwareCipher(),
            ProviderChecks(openAi = { openAiAdaptersTo(openAi.baseUrl.removeSuffix("/v1"), it).probe() }),
            chatGpt = issuer.builder,
        )
    }

    /** The addresses opened; the user approves each at once unless [approving] is off. */
    private val opened = mutableListOf<String>()
    private val opening = MutableStateFlow(0)
    private var approving = true
    private var holds = 0
    private val runs by lazy {
        SignInRuns(
            scope,
            services.chatGptSignIns,
            hold = { AutoCloseable { holds-- }.also { holds++ } },
            opener = { url, _ ->
                opened += url
                opening.value = opened.size
                if (approving) issuer.approve(url)
                // Not told as opened: the user counts as never having left.
                OpenResult.OPENED
            },
            front = MutableStateFlow(FrontState(inFront = true)),
            callback = { CallbackText("PhoneAgent", "Go back to the app") },
        )
    }
    private val ended = mutableListOf<Pair<SecretRef, Boolean>>()
    private var usage = OpenResult.OPENED

    /** Holds the usage page back until completed; how often it was asked for. */
    private var usageGate: CompletableDeferred<Unit>? = null
    private var usagePages = 0

    /** What the system clears as the activity goes for good. */
    private val activity = ViewModelStore()
    private val model by lazy {
        val factory =
            viewModelFactory {
                initializer {
                    PlanViewModel(
                        services,
                        runs,
                        end = { ref, delete ->
                            ended += ref to delete
                            services.endSignIn(ref, delete)
                        },
                        usage = {
                            usagePages++
                            usageGate?.await()
                            usage
                        },
                    )
                }
            }
        ViewModelProvider.create(activity, factory)[PlanViewModel::class]
    }

    @Before
    fun main() = Dispatchers.setMain(main)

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
        val page = runBlocking { withTimeoutOrNull(30.seconds) { model.page.first(what) } }
        assertNotNull("the page stays at ${model.page.value}", page)
        return checkNotNull(page)
    }

    /** Waits until the browser opened [times] times. */
    private fun opens(times: Int) = runBlocking { withTimeout(30.seconds) { opening.first { it == times } } }

    private fun signedIn(access: PlanAccess = PlanAccess.READY): PlanPage {
        model.signIn()
        return shows { page -> !page.busy && page.signIns.orEmpty().any { it.access == access } }
    }

    private fun chosen(ref: SecretRef): PlanModelChoice {
        model.listModels(ref)
        val choice = checkNotNull(shows { it.choice != null && !it.busy }.choice)
        model.choose(choice.models.first())
        return checkNotNull(model.page.value.choice)
    }

    /** Chooses [chosen] with the switch at [images], and saves just that. */
    private fun saves(
        ref: SecretRef,
        chosen: PlanModel,
        images: Boolean,
    ): PlanPage {
        model.choose(chosen)
        model.readImages(images)
        model.testAndSave()
        val saved = shows { it.work is PlanWork.Tested && it.inUse != null }
        assertTrue("${saved.work}", (saved.work as PlanWork.Tested).outcome is PlanOutcome.Saved)
        assertEquals(listOf(ref, null), listOf(saved.inUse, saved.choice))
        val kept =
            (services.state.value as SettingsState.Ready)
                .settings!!
                .providers
                .single()
                .models
                .single()
        assertEquals(listOf(chosen.id, images), listOf(kept.id, kept.capabilities.vision))
        return saved
    }

    @Test
    fun fromSigningInToASavedModelToDeleting() {
        assertEquals(emptyList<Any>(), shows { it.signIns != null }.signIns)
        val ref = signedIn().signIns!!.single().ref
        assertEquals(SignInEnd.SIGNED_IN, (model.page.value.run as SignInRun.Ended).end)

        val choice = chosen(ref)
        assertEquals(listOf("Test Plan", "test-text-model", "test-other-model"), choice.models.map { it.name })
        assertEquals(PlanModel(PLAN_MODEL, "Test Plan", readsImages = true), choice.chosen)
        val images =
            choice.models.map {
                model.choose(it)
                model.page.value.choice!!
                    .readsImages
            }
        assertEquals("said to, said not to, not said", listOf(true, false, true), images)
        saves(ref, choice.models[1], images = true)
        chosen(ref)
        val saved = saves(ref, choice.models[2], images = false)

        model.end(saved.signIns!!.single(), delete = true)
        val gone = shows { it.work is PlanWork.Ended && it.signIns!!.isEmpty() && it.inUse == null }
        assertTrue(((gone.work as PlanWork.Ended).result as SignInEnded.Deleted).removed.deleted)
        assertEquals(listOf(ref to true), ended)
    }

    @Test
    fun signingOutKeepsTheSignInToSignInAgainWith() {
        val page = signedIn()
        model.end(page.signIns!!.single(), delete = false)
        val out = shows { it.work is PlanWork.Ended && it.signIns!!.none { kept -> kept.access == PlanAccess.READY } }
        assertEquals(listOf(page.signIns.single().ref to false), ended)

        model.signIn(out.signIns!!.single())
        val back = shows { !it.busy && it.signIns!!.any { kept -> kept.access == PlanAccess.READY } }
        assertEquals(listOf(page.signIns.single().ref), back.signIns!!.map { it.ref })
        assertEquals("the consent is asked for only when plan use is off", false, "prompt=consent" in opened.last())
        assertEquals(PlanWork.Idle, back.work)
    }

    @Test
    fun allowingThePlanAsksForItsConsentAgain() {
        issuer.scopes = ChatGptEndpoints.SCOPES.removeSuffix(" " + ChatGptEndpoints.PLAN_SCOPE)
        val off = signedIn(PlanAccess.PLAN_OFF)
        issuer.scopes = ChatGptEndpoints.SCOPES
        model.signIn(off.signIns!!.single())
        shows { !it.busy && it.signIns!!.single().access == PlanAccess.READY }
        assertTrue("prompt=consent" in opened.last())
    }

    @Test
    fun whileSigningInNothingElseStartsAndLeavingEndsIt() {
        val ref = signedIn().signIns!!.single().ref
        approving = false
        model.signIn()
        assertTrue(shows { it.busy }.run == SignInRun.Working)
        opens(2)
        model.listModels(ref)
        model.end(
            model.page.value.signIns!!
                .single(),
            delete = true,
        )
        model.signIn()
        assertEquals(PlanWork.Idle, model.page.value.work)
        assertEquals(emptyList<Any>(), ended)

        model.leave()
        shows { it.run == SignInRun.None }
        assertEquals(0, holds)
        assertEquals("the kept one and the one that was left", 2, opened.size)
    }

    @Test
    fun goingAwayWithTheActivityDoesNotEndTheSignIn() {
        approving = false
        model.signIn()
        opens(1)
        activity.clear()
        assertEquals(listOf(SignInRun.Working, 1), listOf(runs.state.value, holds))
        issuer.approve(opened.last())
        val run = runBlocking { withTimeoutOrNull(30.seconds) { runs.state.first { it != SignInRun.Working } } }
        assertEquals("the user agreed in the browser", SignInEnd.SIGNED_IN, (run as? SignInRun.Ended)?.end)
    }

    @Test
    fun whileAModelIsTestedNothingElseStartsOrChanges() {
        val ref = signedIn().signIns!!.single().ref
        val choice = chosen(ref)
        val hold = openAi.holdTrials()
        model.testAndSave()
        runBlocking { withTimeout(30.seconds) { hold.arrival.await() } }
        model.choose(choice.models[1])
        model.readImages(false)
        model.signIn()
        model.leave()
        val page = model.page.value
        assertEquals(listOf(PlanWork.Testing(choice.models[0]), choice), listOf(page.work, page.choice))
        assertEquals("no other sign-in", 1, opened.size)
        hold.release()
        assertTrue((shows { !it.busy }.work as PlanWork.Tested).outcome is PlanOutcome.Saved)
    }

    @Test
    fun afterAFailedTestTheChoiceStaysToTryAgain() {
        val choice = chosen(signedIn().signIns!!.single().ref)
        openAi.trialStatus = 400
        model.testAndSave()
        val page = shows { !it.busy }
        assertTrue("${page.work}", (page.work as PlanWork.Tested).outcome is PlanOutcome.Failed)
        assertEquals(choice, page.choice)
    }

    @Test
    fun leavingClearsWhatWasToldAndTheChoice() {
        val ref = signedIn().signIns!!.single().ref
        chosen(ref)
        val told =
            OpenResult.entries.associateWith { result ->
                usage = result
                model.openUsage()
                model.page.value.work
            }
        val untold = mapOf(OpenResult.OPENED to PlanWork.Idle)
        assertEquals(OpenResult.entries.associateWith { untold[it] ?: PlanWork.PageNotOpened(it) }, told)
        model.leave()
        val page = model.page.value
        assertEquals(listOf(PlanWork.Idle, null, SignInRun.None), listOf(page.work, page.choice, page.run))
    }

    @Test
    fun whileTheUsagePageOpensNothingElseStarts() {
        val kept = signedIn().signIns!!.single()
        val gate = CompletableDeferred<Unit>()
        usageGate = gate
        model.openUsage()
        val busy = model.page.value.busy
        model.openUsage()
        model.end(kept, delete = false)
        model.signIn()
        val meanwhile = listOf(busy, usagePages, ended.size, opened.size)
        assertEquals("busy, pages, sign-outs, sign-ins", listOf(true, 1, 0, 1), meanwhile)

        gate.complete(Unit)
        assertEquals(PlanWork.Idle, shows { !it.busy }.work)
        model.end(kept, delete = false)
        assertEquals("then it goes on", 1, ended.size)
    }

    @Test
    fun signingOutOrDeletingTakesBackThatTheUserIsSignedIn() {
        val used = mutableSetOf<SecretRef>()
        val told =
            listOf(false, true).associateWith { delete ->
                model.signIn()
                val page =
                    shows {
                        it.run is SignInRun.Ended &&
                            it.signIns.orEmpty().any { kept -> kept.access == PlanAccess.READY && kept.ref !in used }
                    }
                val kept = page.signIns!!.single { it.access == PlanAccess.READY && it.ref !in used }
                used += kept.ref
                model.end(kept, delete)
                shows { it.work is PlanWork.Ended }.run
            }
        assertEquals("by whether it was deleted", mapOf(false to SignInRun.None, true to SignInRun.None), told)
    }

    @Test
    fun withoutAListThereIsNothingToChoose() {
        val ref = signedIn().signIns!!.single().ref
        openAi.listingStatus = 503
        model.listModels(ref)
        assertEquals(PlanWork.NoModels(ModelErrorKind.OVERLOADED), shows { !it.busy }.work)
        openAi.listingStatus = 200
        openAi.listing = """{"models":[]}"""
        model.listModels(ref)
        assertEquals(PlanWork.NoModels(null), shows { it.work is PlanWork.NoModels && it.work.kind == null }.work)
        assertEquals(null, model.page.value.choice)
    }

    @Test
    fun aFailureNobodyExpectedIsToldAndThePageGoesOn() {
        val broken = PlanViewModel(services, runs, end = { _, _ -> error("someone@example.test") }, usage = { usage })
        val kept = signedIn().signIns!!.single()
        broken.end(kept, delete = false)
        assertEquals(PlanWork.Error, broken.page.value.work)
        assertFalse(broken.page.value.busy)
        val logged = ShadowLog.getLogsForTag("PhoneAgentPlan").map { it.msg }
        assertEquals(listOf("ChatGPT settings work failed (java.lang.IllegalStateException)"), logged)
        runBlocking { checkNotNull(broken.viewModelScope.coroutineContext[Job]).cancelAndJoin() }
    }

    private companion object {
        const val CATALOG =
            """{"models":[{"slug":"test-plan-model","display_name":"Test Plan","visibility":"list",""" +
                """"architecture":{"input_modalities":["text","image"]}},""" +
                """{"slug":"test-text-model","visibility":"list","architecture":{"input_modalities":["text"]}},""" +
                """{"slug":"test-other-model","visibility":"list"}]}"""
    }
}
