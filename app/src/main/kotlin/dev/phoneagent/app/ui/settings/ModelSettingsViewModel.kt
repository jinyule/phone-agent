package dev.phoneagent.app.ui.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.ResetLeftover
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.setup.FormPreset
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.ids.ModelId
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the settings screen can ask for. */
internal interface SettingsActions {
    /**
     * The user changed the form (ignored before it is shown, and while it is being tested). Naming another main model
     * replaces the context window with that model's ([ProviderForm.editedFrom]).
     */
    fun edit(form: ProviderForm)

    /**
     * The user picked [preset] (`null`: custom); what was typed stays (ignored before the form is
     * shown, and while it is being tested).
     */
    fun choosePreset(preset: FormPreset?)

    /** "Test and save" of the current form. */
    fun testAndSave()

    /** Delete the settings and every key (offered when the settings file is broken); says what it could not delete. */
    fun reset()

    /**
     * Delete every saved API key and keep the settings (offered when a key was not stored because
     * the Keystore key that sealed the saved ones reads as missing); says what it could not delete.
     */
    fun clearKeys()
}

/** Where a "test and save" run is. */
internal sealed interface RunState {
    /** Nothing run yet, or the form changed since. */
    data object Idle : RunState

    /** Checking [model] (`null` before the first one). */
    data class Testing(
        val model: ModelId?,
    ) : RunState

    /** Finished with [outcome]. */
    data class Done(
        val outcome: SetupOutcome,
    ) : RunState

    /** Ended by something unexpected; only its class was logged. */
    data object Error : RunState

    /** The last reset could not delete [left] (never empty). */
    data class ResetLeft(
        val left: Set<ResetLeftover>,
    ) : RunState

    /** The saved API keys were cleared, all but [left]. */
    data class KeysCleared(
        val left: Set<ResetLeftover>,
    ) : RunState
}

/**
 * The settings screen's state. The form, key included, lives only here, in memory: it is not put
 * into the saved-state bundle, so the key never reaches disk outside the credential store.
 *
 * Nothing its work throws reaches the thread's uncaught handler: an unexpected failure ends as
 * [RunState.Error] (cancellation, when the screen goes away, is not a failure).
 *
 * While a "test and save" runs ([RunState.Testing]) the form cannot change: the screen disables it
 * and edits are ignored. The form a saved run shows afterwards is therefore the one it tested,
 * never one that replaced later input.
 *
 * The form is set once, from the first ready settings: at once when the process has loaded them
 * already, else when the load this view model starts ends. Until then [settings] is
 * [SettingsState.Loading] and edits are ignored; afterwards loads change [settings] only, never
 * the form, so a reload that ends after the screen offered the form does not replace what the
 * user typed.
 */
internal class ModelSettingsViewModel(
    private val services: ModelServices,
) : ViewModel(),
    SettingsActions {
    private val currentSettings = MutableStateFlow<SettingsState>(SettingsState.Loading)

    /** The settings as loaded or saved, once the form is set from them ([SettingsState.Loading] before). */
    val settings: StateFlow<SettingsState> = currentSettings.asStateFlow()

    private val currentForm = MutableStateFlow(ProviderForm.start(null))

    /** Whether the form was set from loaded settings; only on the main thread. */
    private var formSet = false

    /** The form being edited. */
    val form: StateFlow<ProviderForm> = currentForm.asStateFlow()

    private val currentRun = MutableStateFlow<RunState>(RunState.Idle)

    /** The last "test and save". */
    val run: StateFlow<RunState> = currentRun.asStateFlow()

    private val failures =
        CoroutineExceptionHandler { _, failure ->
            // Only the class: a message can quote the form, key included.
            Log.w(TAG, "settings work failed (${failure.javaClass.name})")
            currentRun.value = RunState.Error
        }

    init {
        show(services.state.value)
        viewModelScope.launch(failures) { services.state.collect(::show) }
        viewModelScope.launch(failures) { services.reload() }
    }

    /** Shows [state]; the first ready settings also set the form. */
    private fun show(state: SettingsState) {
        if (state is SettingsState.Ready && !formSet) {
            currentForm.value = ProviderForm.of(state.settings)
            formSet = true
        }
        currentSettings.value = state
    }

    override fun edit(form: ProviderForm) {
        if (!formSet || currentRun.value is RunState.Testing) return
        val saved = (services.state.value as? SettingsState.Ready)?.settings
        currentForm.value = form.editedFrom(currentForm.value, saved)
    }

    override fun choosePreset(preset: FormPreset?) {
        if (!formSet || currentRun.value is RunState.Testing) return
        currentForm.value = currentForm.value.switchedTo(preset)
    }

    override fun testAndSave() {
        if (currentRun.value is RunState.Testing) return
        currentRun.value = RunState.Testing(null)
        val form = currentForm.value
        viewModelScope.launch(failures) {
            val outcome = services.testAndSave(form) { currentRun.value = RunState.Testing(it) }
            if (outcome is SetupOutcome.Saved) currentForm.value = ProviderForm.of(outcome.settings)
            currentRun.value = RunState.Done(outcome)
        }
    }

    override fun reset() {
        viewModelScope.launch(failures) {
            val reset = services.reset()
            currentForm.value = ProviderForm.start(null)
            currentRun.value = if (reset.left.isEmpty()) RunState.Idle else RunState.ResetLeft(reset.left)
        }
    }

    /** Clears the saved API keys; the form, a key typed into it included, stays for the next save. */
    override fun clearKeys() {
        if (currentRun.value is RunState.Testing) return
        viewModelScope.launch(failures) {
            currentRun.value = RunState.KeysCleared(services.clearKeys().left)
        }
    }

    companion object {
        private const val TAG = "PhoneAgentSettings"

        /** Builds the view model on the process-wide [ModelServices]. */
        val Factory: ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                    ModelSettingsViewModel(ModelServices.of(app))
                }
            }
    }
}
