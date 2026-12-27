package dev.phoneagent.app.ui.computer

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.phoneagent.app.server.Confirm
import dev.phoneagent.app.server.ServerCounts
import dev.phoneagent.app.server.ServerState
import dev.phoneagent.app.server.ToolServerHub
import dev.phoneagent.app.server.ToolServerService
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.server.ToolServerState
import dev.phoneagent.app.server.serverPort
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

/** What the computer page can ask for. */
internal interface ComputerActions {
    /** Turns the server's setting [on] or off; on also starts its service (the page is visible). */
    fun turn(on: Boolean)

    /** Listens on the port typed as [text] from now on, unless it is not a port the server takes. */
    fun choosePort(text: String)

    /** What a computer's task does with an action that needs confirming. */
    fun chooseConfirm(confirm: Confirm)

    /** Whether a computer's task gets screenshots. */
    fun chooseScreenshots(on: Boolean)

    /** Allows the computer's calls again after the user paused them. */
    fun allow()

    /** Pairs a new token made on the phone, shown once ([ComputerPage.token]). */
    fun newToken()

    /** The token was shown: it is forgotten. */
    fun tokenSeen()

    /** Forgets the paired computer. */
    fun unpair()

    /** Replaces settings that cannot be read with the defaults. */
    fun reset()
}

/** Why the page's last change did not take. */
internal enum class ComputerProblem {
    /** The port typed is not a number in 1024–65535. */
    PORT,

    /** The settings or the pairing could not be written. */
    STORAGE,
}

/**
 * What the computer page shows.
 *
 * @property stored the settings and the pairing as read, `null` until they are.
 * @property server what the server does, as the shell is told it ([ToolServerHub.stateFor]).
 * @property counts the connections the server did not serve, since the process started.
 * @property token a token made on the phone, until the user has seen it; never saved.
 * @property problem why the last change did not take, until the next one.
 * @property paused whether the user paused the computer and has not allowed it since, whatever the
 *   server does ([dev.phoneagent.app.server.KeptPause.paused]).
 * @property pauseUnsaved whether the last save of the pause failed, until one succeeds.
 */
internal data class ComputerPage(
    val stored: ToolServerState.Loaded? = null,
    val server: ServerState = ServerState.Starting,
    val counts: ServerCounts = ServerCounts(),
    val token: String? = null,
    val problem: ComputerProblem? = null,
    val paused: Boolean = false,
    val pauseUnsaved: Boolean = false,
)

/**
 * The computer page's state over [hub]. A token made on the phone lives only here, in memory: it is
 * not put into the saved-state bundle, so it reaches no disk, and it is dropped once seen. Turning
 * the setting on starts the server's service through [startService], from the visible page.
 * Nothing its work throws reaches the thread's uncaught handler (only the class is logged).
 */
internal class ComputerViewModel(
    private val hub: ToolServerHub,
    private val startService: () -> Unit,
) : ViewModel(),
    ComputerActions {
    private val token = MutableStateFlow<String?>(null)
    private val problem = MutableStateFlow<ComputerProblem?>(null)
    private val failures =
        CoroutineExceptionHandler {
            _,
            failure,
            ->
            Log.w(TAG, "page work failed (${failure.javaClass.name})")
        }

    /** What the page shows. */
    val page: StateFlow<ComputerPage> =
        combine(
            combine(hub.store.state, hub.state, hub.counts, token, problem) { stored, _, counts, token, problem ->
                ComputerPage(stored as? ToolServerState.Loaded, hub.stateFor(stored), counts, token, problem)
            },
            hub.kept.paused,
            hub.kept.unsaved,
        ) { page, paused, unsaved -> page.copy(paused = paused == true, pauseUnsaved = unsaved) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ComputerPage())

    init {
        viewModelScope.launch(failures) { hub.settingOn() }
        // Also with the setting off and no service: the pause the user left is shown, and can be let go.
        viewModelScope.launch(failures) { hub.kept.load() }
    }

    override fun turn(on: Boolean) {
        change({ it.copy(enabled = on) }) { if (on) startService() }
    }

    override fun choosePort(text: String) {
        val port = serverPort(text)
        if (port == null) {
            problem.value = ComputerProblem.PORT
            return
        }
        change({ it.copy(port = port) })
    }

    override fun chooseConfirm(confirm: Confirm) {
        change({ it.copy(confirm = confirm) })
    }

    override fun chooseScreenshots(on: Boolean) {
        change({ it.copy(screenshots = on) })
    }

    override fun allow() {
        hub.allow()
    }

    override fun newToken() {
        written { token.value = hub.newToken() }
    }

    override fun tokenSeen() {
        token.value = null
    }

    override fun unpair() {
        written { hub.unpair() }
    }

    override fun reset() {
        written { hub.update { ToolServerSettings() } }
    }

    private fun change(
        change: (ToolServerSettings) -> ToolServerSettings,
        then: () -> Unit = {},
    ) {
        written {
            hub.update(change)
            then()
        }
    }

    /** Runs [write], showing [ComputerProblem.STORAGE] when it fails with an [IOException]. */
    private fun written(write: suspend () -> Unit) {
        problem.value = null
        viewModelScope.launch(failures) {
            try {
                write()
            } catch (failed: IOException) {
                // Nothing changed; only the class is logged (a message may name the app's files).
                Log.w(TAG, "cannot write the server's files (${failed.javaClass.name})")
                problem.value = ComputerProblem.STORAGE
            }
        }
    }

    companion object {
        private const val TAG = "PhoneAgentServer"

        /** Builds the view model on the process's hub. */
        val Factory: ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                    ComputerViewModel(ToolServerHub.of(app)) { ToolServerService.start(app) }
                }
            }
    }
}
