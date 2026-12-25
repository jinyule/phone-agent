package dev.phoneagent.app.model.setup

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.AppCredentials
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PLAN_MODEL
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignOutEnd
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsLoad
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.model.openai.ProviderPresets
import dev.phoneagent.core.testing.openAiAdaptersTo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Listing, testing and saving a ChatGPT plan's model, and what else may happen to the sign-in meanwhile. */
@RunWith(AndroidJUnit4::class)
class PlanSetupTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val openAi = FakeProvider().apply { listing = CATALOG }
    private val filesDir by lazy { File(folder.root, "files").apply { mkdirs() } }

    /** The credentials the last check was made on. */
    private var checkedWith: CredentialResolver? = null
    private val checks =
        ProviderChecks(
            openAi = { credentials ->
                checkedWith = credentials
                openAiAdaptersTo(openAi.baseUrl.removeSuffix("/v1"), credentials).probe()
            },
        )
    private val services by lazy {
        ModelServices(
            lazyOf(filesDir),
            lazyOf(folder.newFolder()),
            SoftwareCipher(),
            checks,
            chatGpt = issuer.builder,
        )
    }

    @After
    fun close() {
        openAi.close()
        issuer.close()
    }

    private suspend fun signIn(
        again: Boolean = false,
        ref: SecretRef = PLAN_REF,
    ) {
        val chatGpt = services.chatGptSignIns.chatGpt()
        val page = if (again) chatGpt.signInAgain(ref) else chatGpt.newRegistration(ref)
        if (again) services.chatGptSignIns.signingIn(ref)
        val result = page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent")).result
        if (again) services.chatGptSignIns.signingIn(ref)
        check(result.signedIn) { result }
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60.seconds, block) }

    private fun onDisk(): ModelSettings? =
        when (val load = ModelSettingsFile(File(filesDir, ModelSettingsFile.NAME)).load()) {
            SettingsLoad.Empty -> null
            is SettingsLoad.Loaded -> load.settings
            is SettingsLoad.Broken -> error("${load.problem}")
        }

    private fun trials() = openAi.requests.filter { it.path == "/v1/responses" }

    @Test
    fun theModelsAreTheOnesThePlanShows() =
        test {
            signIn()
            assertEquals(
                PlanModels.Listed(
                    listOf(PlanModel(PLAN_MODEL, "Test Plan"), PlanModel(OTHER_MODEL, OTHER_MODEL.value)),
                ),
                services.planModels(PLAN_REF),
            )
            assertEquals(
                listOf(FakeProvider.Seen("GET", "/v1/models", "Bearer test-access-1", null)),
                openAi.requests.toList(),
            )

            openAi.listingStatus = 503
            assertEquals(PlanModels.Failed(ModelErrorKind.OVERLOADED), services.planModels(PLAN_REF))
            assertEquals(PlanModels.Failed(ModelErrorKind.AUTH), services.planModels(SecretRef("chatgpt/none")))
        }

    @Test
    fun aModelThatPassesIsSavedForTheSignIn() =
        test {
            signIn()
            for (images in listOf(true, false)) {
                val outcome = services.testAndSavePlan(CHOICE.copy(readsImages = images))

                val settings = checkNotNull((outcome as? PlanOutcome.Saved)?.settings) { outcome }
                assertEquals(settings, onDisk())
                assertEquals(settings, (services.state.value as SettingsState.Ready).settings)
                val provider = settings.providers.single()
                assertEquals(ProviderPresets.CHATGPT.id, provider.profile.preset)
                assertEquals(Credential.ChatGptPlan(PLAN_REF), provider.profile.credential)
                val model = provider.models.single()
                assertEquals(
                    listOf(PLAN_MODEL, images, WindowSource.DEFAULT),
                    listOf(model.id, model.capabilities.vision, model.windowSource),
                )
                assertEquals(PLAN_MODEL, settings.binding(ModelRole.MAIN).model)
            }
            val sent = trials().map { it.authorization to it.model }
            assertEquals(List(2) { "Bearer test-access-1" to PLAN_MODEL.value }, sent)
        }

    /** The list's word on the window and on images goes over the default and the user's choice. */
    @Test
    fun whatTheListSaysOfAModelIsSaved() =
        test {
            openAi.listing =
                """{"models":[{"slug":"test-plan-model","visibility":"list","context_window":200000,""" +
                """"architecture":{"input_modalities":["text","image"]}}]}"""
            signIn()
            saved(services.testAndSavePlan(CHOICE.copy(readsImages = false)))
            val model =
                onDisk()
                    ?.providers
                    ?.single()
                    ?.models
                    ?.single()
            assertEquals(
                listOf(200_000, WindowSource.LISTING, true),
                listOf(model?.capabilities?.contextTokens, model?.windowSource, model?.capabilities?.vision),
            )
        }

    @Test
    fun withoutAGoodSignInNothingIsSentNorSaved() =
        test {
            assertEquals(PlanOutcome.NotSignedIn(PlanAccess.SIGN_IN_NEEDED), services.testAndSavePlan(CHOICE))
            issuer.scopes = ChatGptEndpoints.SCOPES.removeSuffix(" " + ChatGptEndpoints.PLAN_SCOPE)
            signIn()
            assertEquals(PlanOutcome.NotSignedIn(PlanAccess.PLAN_OFF), services.testAndSavePlan(CHOICE))
            assertEquals(emptyList<FakeProvider.Seen>(), openAi.requests.toList())
            assertEquals(null, onDisk())
        }

    @Test
    fun aCheckGetsTheTokenOfItsOwnSignInOnly() =
        test {
            val another = SecretRef("chatgpt/test-2")
            signIn()
            signIn(ref = another)
            services.planModels(PLAN_REF)
            val credentials = checkNotNull(checkedWith)

            assertEquals("test-access-1", credentials.secret(Credential.ChatGptPlan(PLAN_REF), null)?.value)
            val others = listOf(Credential.ChatGptPlan(another), Credential.ApiKey(PLAN_REF), Credential.None)
            val answered =
                others.filter { other ->
                    try {
                        credentials.secret(other, null)
                        true
                    } catch (expected: ModelError.Auth) {
                        false
                    }
                }
            assertEquals(emptyList<Credential>(), answered)
        }

    @Test
    fun aModelThatFailsIsNotSaved() =
        test {
            signIn()
            openAi.trialStatus = 404
            val failed = services.testAndSavePlan(CHOICE) as PlanOutcome.Failed
            assertEquals(CheckStep.TOOL_CALL, failed.report.step)
            val hidden = services.testAndSavePlan(CHOICE.copy(model = ModelId("hidden"))) as PlanOutcome.Failed
            assertEquals(KeyFailure.NOT_IN_CATALOG, hidden.report.reason)
            assertEquals(null, onDisk())
        }

    private fun tokensSent() = openAi.requests.map { it.authorization?.removePrefix("Bearer ") }

    @Test
    fun aTokenRefusedDuringTheTestIsRenewedAndNotSentAgain() =
        test {
            signIn()
            openAi.refusedTokens = setOf("test-access-1")
            val outcome = services.testAndSavePlan(CHOICE)
            val renewed = List(tokensSent().size - 1) { "test-access-2" }
            assertEquals(listOf("test-access-1") + renewed, tokensSent())
            saved(outcome)
        }

    /** The renewed token is refused too: the test fails, and the next one starts with a new token. */
    @Test
    fun aTokenRefusedForGoodInATestIsNotSentInTheNext() =
        test {
            signIn()
            openAi.refusedTokens = setOf("test-access-1", "test-access-2")
            val refused = services.testAndSavePlan(CHOICE)
            assertTrue("$refused", refused is PlanOutcome.Failed)
            assertEquals(listOf("test-access-1", "test-access-2"), tokensSent())

            val outcome = services.testAndSavePlan(CHOICE)
            assertEquals(setOf("test-access-3"), tokensSent().drop(2).toSet())
            saved(outcome)
        }

    @Test
    fun brokenSettingsAreLeftAsTheyAre() =
        test {
            File(filesDir, ModelSettingsFile.NAME).writeText("{")
            signIn()
            assertEquals(PlanOutcome.SettingsBroken, services.testAndSavePlan(CHOICE))
            assertEquals(emptyList<FakeProvider.Seen>(), openAi.requests.toList())
            assertEquals("{", File(filesDir, ModelSettingsFile.NAME).readText())
        }

    @Test
    fun settingsThatCannotBeWrittenAreNotSaved() =
        test {
            signIn()
            services.reload()
            val before = services.state.value
            check(filesDir.deleteRecursively() && filesDir.createNewFile())
            assertEquals(PlanOutcome.NotSaved, services.testAndSavePlan(CHOICE))
            assertEquals(before, services.state.value)
        }

    /**
     * Starts a save, and [other] while its trial is on its way. [other] must wait until the save is
     * over: returns what both came to.
     */
    private suspend fun <T> CoroutineScope.duringTheTrial(other: suspend () -> T): Pair<PlanOutcome, T> {
        val hold = openAi.holdTrials()
        val save = async { services.testAndSavePlan(CHOICE) }
        hold.arrival.await()
        val meanwhile: Deferred<T> = async { other() }
        delay(MEANWHILE)
        assertFalse("it waits for the save", meanwhile.isCompleted)
        assertEquals("nothing is saved yet", null, onDisk())
        hold.release()
        return save.await() to meanwhile.await()
    }

    private fun saved(outcome: PlanOutcome) = assertTrue("$outcome", outcome is PlanOutcome.Saved)

    @Test
    fun signingOutWaitsForTheSave() =
        test {
            signIn()
            val (save, out) = duringTheTrial { services.endSignIn(PLAN_REF) }
            saved(save)
            assertEquals(SignInEnded.SignedOut(SignOutEnd.CONFIRMED), out)
            assertEquals(PlanAccess.SIGN_IN_NEEDED, services.chatGptSignIns.access(PLAN_REF))
            assertEquals("signing out keeps the settings", (save as PlanOutcome.Saved).settings, onDisk())
        }

    @Test
    fun deletingWaitsForTheSaveAndUndoesIt() =
        test {
            signIn()
            val (save, removed) = duringTheTrial { services.endSignIn(PLAN_REF, delete = true) }
            saved(save)
            assertTrue((removed as SignInEnded.Deleted).removed.deleted)
            assertEquals(null, onDisk())
            assertEquals(SettingsState.Ready(null, emptyMap()), services.state.value)
        }

    @Test
    fun readingTheSettingsAgainWaitsForTheSave() =
        test {
            signIn()
            val (save, state) = duringTheTrial { services.reload() }
            saved(save)
            assertEquals((save as PlanOutcome.Saved).settings, (state as SettingsState.Ready).settings)
        }

    @Test
    fun aResetWaitsForTheSaveAndUndoesItButKeepsTheSignIn() =
        test {
            signIn()
            val (save, _) = duringTheTrial { services.reset() }
            saved(save)
            assertEquals(null, onDisk())
            assertEquals(PlanAccess.READY, services.chatGptSignIns.access(PLAN_REF))
        }

    @Test
    fun anotherSaveWaitsForTheFirst() =
        test {
            signIn()
            val (first, second) =
                duringTheTrial { services.testAndSavePlan(CHOICE.copy(model = OTHER_MODEL)) }
            saved(first)
            saved(second)
            assertEquals(OTHER_MODEL, onDisk()?.binding(ModelRole.MAIN)?.model)
            assertEquals(listOf(PLAN_MODEL.value, OTHER_MODEL.value), trials().map { it.model })
        }

    /** The user is in the browser meanwhile, so signing in again does not wait: the save is refused. */
    @Test
    fun afterSigningInAgainMeanwhileTheModelIsNotSaved() =
        test {
            signIn()
            val hold = openAi.holdTrials()
            val save = async { services.testAndSavePlan(CHOICE) }
            hold.arrival.await()
            signIn(again = true)
            hold.release()
            assertEquals(PlanOutcome.SignInChanged, save.await())
            assertEquals(null, onDisk())
            saved(services.testAndSavePlan(CHOICE))
        }

    @Test
    fun aSignInThatEndedDuringTheTrialIsNotSaved() =
        test {
            signIn()
            val hold = openAi.holdTrials()
            val save = async { services.testAndSavePlan(CHOICE) }
            hold.arrival.await()
            issuer.ended = true
            val sessions = services.chatGptSignIns.sessions()
            try {
                sessions.secret(PLAN_REF, rejected = sessions.secret(PLAN_REF, null))
                error("renewed")
            } catch (expected: ModelError.SignInExpired) {
                // The user ended the sign-in in ChatGPT's settings.
            }
            hold.release()
            assertEquals(PlanOutcome.NotSignedIn(PlanAccess.SIGN_IN_NEEDED), save.await())
            assertEquals(null, onDisk())
        }

    @Test
    fun aSaveCancelledDuringTheTrialSavesNothing() =
        test {
            signIn()
            val hold = openAi.holdTrials()
            val save = async { services.testAndSavePlan(CHOICE) }
            hold.arrival.await()
            save.cancelAndJoin()
            hold.release()
            assertEquals(null, onDisk())
            saved(services.testAndSavePlan(CHOICE))
        }

    private fun setup(io: CoroutineDispatcher = Dispatchers.IO) =
        PlanSetup(
            services.chatGptSignIns,
            AppCredentials(services.credentials, services.chatGptSignIns),
            ModelSettingsFile(File(filesDir, ModelSettingsFile.NAME)),
            checks,
            io,
        )

    @Test
    fun aSaveCancelledAsItsWritesBeginStillWritesAndTellsWhatItWrote() =
        test {
            signIn()
            val told = mutableListOf<ModelSettings?>()
            lateinit var save: Deferred<PlanOutcome>
            save =
                async(start = CoroutineStart.LAZY) {
                    setup().testAndSave(CHOICE, onSaved = { told += it }) { writes ->
                        save.cancel()
                        writes()
                    }
                }
            save.join()
            assertTrue(save.isCancelled)
            assertNotNull(onDisk())
            assertEquals(listOf(onDisk()), told)
        }

    private companion object {
        val OTHER_MODEL = ModelId("test-other-model")
        val CHOICE = PlanChoice(PLAN_REF, PLAN_MODEL, readsImages = true)
        const val CATALOG =
            """{"models":[{"slug":"test-plan-model","display_name":"Test Plan","visibility":"list"},""" +
                """{"slug":"hidden","visibility":"hide"},""" +
                """{"slug":"test-other-model","visibility":"list"}]}"""

        /** Long enough for something that does not wait to finish. */
        val MEANWHILE = 500.milliseconds
    }
}
