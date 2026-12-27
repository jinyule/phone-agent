package dev.phoneagent.app.ui.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.KeptSignIn
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.model.chatgpt.SignInRuns
import dev.phoneagent.app.model.setup.PlanChoice
import dev.phoneagent.app.model.setup.PlanModel
import dev.phoneagent.app.model.setup.PlanModels
import dev.phoneagent.app.model.setup.PlanOutcome
import dev.phoneagent.app.signin.AppSignIns
import dev.phoneagent.app.signin.endSignIn
import dev.phoneagent.app.signin.openPlanUsage
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the user can do on the ChatGPT part of the model settings. */
internal interface PlanActions {
    /** Signs in: again to [again], allowing plan use anew when it is off, or to a new sign-in. */
    fun signIn(again: KeptSignIn? = null)

    /** Ends the sign-in under way. */
    fun cancelSignIn()

    /** Signs out of [signIn], or with [delete] deletes it, stopping a task that uses it. */
    fun end(
        signIn: KeptSignIn,
        delete: Boolean,
    )

    /** Asks for the models the plan of [ref] offers, to choose one. */
    fun listModels(ref: SecretRef)

    /** Chooses [model] of the listed ones. */
    fun choose(model: PlanModel)

    /** Whether the chosen model gets screenshots. */
    fun readImages(on: Boolean)

    /** Tests the chosen model and saves it as the one tasks use. */
    fun testAndSave()

    /** Opens ChatGPT's page on how much of the plan this app used. */
    fun openUsage()
}

/**
 * The ChatGPT part of the model settings.
 *
 * @property signIns the sign-ins kept, `null` until they are read.
 * @property unlisted whether they cannot be read now.
 * @property inUse the sign-in the saved main model uses, if one.
 * @property run the sign-in attempt under way, or how the last one went.
 * @property work what else is under way, or how it went.
 * @property choice the models to choose from, once asked for.
 */
internal data class PlanPage(
    val signIns: List<KeptSignIn>? = null,
    val unlisted: Boolean = false,
    val inUse: SecretRef? = null,
    val run: SignInRun = SignInRun.None,
    val work: PlanWork = PlanWork.Idle,
    val choice: PlanModelChoice? = null,
) {
    /** Whether something is under way that nothing else may start beside. */
    val busy: Boolean get() = run == SignInRun.Working || work.busy
}

/**
 * The models the plan of [ref] offers, to choose from.
 *
 * @property chosen the one chosen, `null` until the user did.
 * @property readsImages whether the chosen one gets screenshots.
 */
internal data class PlanModelChoice(
    val ref: SecretRef,
    val models: List<PlanModel>,
    val chosen: PlanModel? = null,
    val readsImages: Boolean = false,
)

/** What [PlanViewModel] is doing besides signing in, or how that went. */
internal sealed interface PlanWork {
    /** Whether it is under way. */
    val busy: Boolean get() = false

    /** Nothing, and nothing to tell. */
    data object Idle : PlanWork

    /** Asking ChatGPT for the models. */
    data object Listing : PlanWork {
        override val busy: Boolean get() = true
    }

    /** Testing [model]. */
    data class Testing(
        val model: PlanModel,
    ) : PlanWork {
        override val busy: Boolean get() = true
    }

    /** Signing out or deleting. */
    data object Ending : PlanWork {
        override val busy: Boolean get() = true
    }

    /** Opening the usage page. */
    data object Opening : PlanWork {
        override val busy: Boolean get() = true
    }

    /** ChatGPT listed no model, for [kind]; `null` when its list is empty. */
    data class NoModels(
        val kind: ModelErrorKind?,
    ) : PlanWork

    /** The test of a model ended with [outcome]. */
    data class Tested(
        val outcome: PlanOutcome,
    ) : PlanWork

    /** Signing out or deleting ended with [result]. */
    data class Ended(
        val result: SignInEnded,
    ) : PlanWork

    /** The usage page did not open, for [result]. */
    data class PageNotOpened(
        val result: OpenResult,
    ) : PlanWork

    /** Ended by something unexpected; only its class was logged. */
    data object Error : PlanWork
}

/**
 * The state of the ChatGPT part of the model settings. The attempt itself is the process's
 * ([SignInRuns]) and goes on when this view model goes away, as the system may end the activity
 * while the user is in the browser; [leave] ends it, once the user goes to another page of the app.
 *
 * One thing at a time ([PlanPage.busy]): what comes while another is under way is ignored, as the
 * screen disables it. Nothing here logs or keeps an address, a token or the text of a failure.
 */
internal class PlanViewModel(
    private val services: ModelServices,
    private val runs: SignInRuns,
    private val end: suspend (SecretRef, Boolean) -> SignInEnded,
    private val usage: suspend () -> OpenResult,
) : ViewModel(),
    PlanActions {
    private val current = MutableStateFlow(PlanPage())

    /** What the screen shows. */
    val page: StateFlow<PlanPage> = current.asStateFlow()

    /** Counts the wishes to read the sign-ins again; the last read is the one shown. */
    private val reads = MutableStateFlow(0)

    private val failures =
        CoroutineExceptionHandler { _, failure ->
            // Only the class: a message can quote an address.
            Log.w(TAG, "ChatGPT settings work failed (${failure.javaClass.name})")
            current.update { it.copy(work = PlanWork.Error) }
        }

    init {
        viewModelScope.launch(failures) {
            runs.state.collect { run ->
                current.update { it.copy(run = run) }
                refresh()
            }
        }
        viewModelScope.launch(failures) {
            services.state.collect { state ->
                val main = (state as? SettingsState.Ready)?.settings?.mainCredential()
                current.update { it.copy(inUse = (main as? Credential.ChatGptPlan)?.sessionRef) }
            }
        }
        viewModelScope.launch(failures) {
            reads.collectLatest { _ ->
                val kept = services.chatGptSignIns.kept()
                current.update { it.copy(signIns = kept.orEmpty(), unlisted = kept == null) }
            }
        }
    }

    /** Reads the sign-ins again: a task may have found that one ended. */
    fun refresh() {
        reads.value++
    }

    /** The user went to another page of the app: a sign-in under way ends, and what was told goes. */
    fun leave() {
        runs.leave()
        current.update { if (it.work.busy) it else it.copy(work = PlanWork.Idle, choice = null) }
    }

    override fun signIn(again: KeptSignIn?) {
        if (current.value.busy) return
        current.update { it.copy(work = PlanWork.Idle, choice = null) }
        runs.start(again?.ref, consent = again?.access == PlanAccess.PLAN_OFF)
    }

    override fun cancelSignIn() = runs.cancel()

    override fun end(
        signIn: KeptSignIn,
        delete: Boolean,
    ) = work(PlanWork.Ending) {
        // How the last attempt went is over: it may have signed in the one that ends now.
        runs.leave()
        current.update { it.copy(choice = null) }
        val result = end(signIn.ref, delete)
        refresh()
        PlanWork.Ended(result)
    }

    override fun listModels(ref: SecretRef) =
        work(PlanWork.Listing) {
            current.update { it.copy(choice = null) }
            when (val models = services.planModels(ref)) {
                is PlanModels.Failed -> {
                    // What failed may be the sign-in itself.
                    refresh()
                    PlanWork.NoModels(models.kind)
                }

                is PlanModels.Listed -> {
                    if (models.models.isEmpty()) {
                        PlanWork.NoModels(null)
                    } else {
                        current.update { it.copy(choice = PlanModelChoice(ref, models.models)) }
                        PlanWork.Idle
                    }
                }
            }
        }

    override fun choose(model: PlanModel) =
        // Tasks see more with screenshots: only a model that ChatGPT says reads none starts without.
        current.change { it.copy(chosen = model, readsImages = model.readsImages != false) }

    override fun readImages(on: Boolean) = current.change { it.copy(readsImages = on) }

    override fun testAndSave() {
        val choice = current.value.choice ?: return
        val model = choice.chosen ?: return
        work(PlanWork.Testing(model)) {
            val outcome = services.testAndSavePlan(PlanChoice(choice.ref, model.id, choice.readsImages))
            if (outcome is PlanOutcome.Saved) current.update { it.copy(choice = null) }
            refresh()
            PlanWork.Tested(outcome)
        }
    }

    override fun openUsage() =
        work(PlanWork.Opening) {
            val result = usage()
            if (result == OpenResult.OPENED) PlanWork.Idle else PlanWork.PageNotOpened(result)
        }

    /** Shows [doing] until [block] ends, then what it came to; nothing while something is under way. */
    private fun work(
        doing: PlanWork,
        block: suspend () -> PlanWork,
    ) {
        if (current.value.busy) return
        current.update { it.copy(work = doing) }
        viewModelScope.launch(failures) {
            val done = block()
            current.update { it.copy(work = done) }
        }
    }

    companion object {
        private const val TAG = "PhoneAgentPlan"

        /** Builds the view model on the process's services, sign-in attempts and tasks. */
        val Factory: ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                    val services = ModelServices.of(app)
                    PlanViewModel(
                        services,
                        AppSignIns.of(app),
                        end = { ref, delete -> endSignIn(Tasks.of(app), services, ref, delete) },
                        usage = { openPlanUsage(app) },
                    )
                }
            }
    }
}

/** Changes the choice of a model, unless something is under way. */
private fun MutableStateFlow<PlanPage>.change(how: (PlanModelChoice) -> PlanModelChoice) =
    update { if (it.busy) it else it.copy(choice = it.choice?.let(how)) }
