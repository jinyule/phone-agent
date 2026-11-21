package dev.phoneagent.app.ui.setup

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.AutoSetupActions
import dev.phoneagent.app.setup.PairingActions
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupCoordinator
import dev.phoneagent.app.setup.SetupMonitor
import dev.phoneagent.app.setup.SetupState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * The setup screens' state: the phone's setup as a [SetupMonitor] made in [viewModelScope] reads
 * it ([monitorIn]), watched while a screen shows it. The pairing the user starts runs in the
 * process's [pairing], and the automatic steps in its [autoSetup], so leaving the screen cuts them
 * off nowhere; so does noting that the system asked for notifications ([noteAsked]).
 */
internal class SetupViewModel(
    monitorIn: (CoroutineScope) -> SetupMonitor,
    private val pairing: () -> PairingActions,
    private val autoSetup: () -> AutoSetupActions,
    private val noteAsked: () -> Unit,
) : ViewModel() {
    private val monitor = monitorIn(viewModelScope)

    /** The setup now, or `null` before the first read. */
    val state: StateFlow<SetupState?> = monitor.state

    /** Reads again, for the permission, which has no callback: when a screen comes back. */
    fun refresh() {
        monitor.refresh()
    }

    /** The user asked for a helper launch now. */
    fun retry() {
        monitor.retry()
    }

    /**
     * Does [action] when only the view model has a part in it (a retry, or one of the automatic
     * steps'); `false` for any other.
     */
    fun handled(action: SetupAction): Boolean =
        when {
            action == SetupAction.RETRY_LAUNCH -> {
                retry()
                true
            }

            action == SetupAction.START_AUTO_SETUP -> {
                autoSetup().agree()
                true
            }

            action == SetupAction.REOPEN_ACCESSIBILITY -> {
                autoSetup().reopen()
                true
            }

            action == SetupAction.REPROBE -> {
                autoSetup().reprobe()
                true
            }

            else -> {
                false
            }
        }

    /** "Copy diagnostics" now, or `null` before the first read. */
    fun diagnostics(): String? = monitor.diagnostics()

    /**
     * The user goes to pair ([dev.phoneagent.app.setup.SetupAction.START_PAIRING]), or to pair again
     * ([dev.phoneagent.app.setup.SetupAction.RE_PAIR]).
     */
    fun startPairing() {
        pairing().start()
    }

    /** The user goes to pair while the pairing notification cannot show (design §3.3). */
    fun pairWithoutNotifications() {
        pairing().withoutNotifications()
    }

    /**
     * The system asks for the notification permission now, or answered: noted for good, so that
     * once the user denied it for good no page explains it again (decisions 11-21 04:0x).
     */
    fun notificationsAsked() {
        noteAsked()
    }

    /**
     * A screen is back: a search for the pairing dialog goes on longer, and the pairing goes as
     * usual again once the notification can show.
     */
    fun pairingBack() {
        pairing().touch()
    }

    /** [code] typed on the setup page, with the [port] typed there or `null`. */
    fun submitPairing(
        code: PairingDigits,
        port: Int?,
    ) {
        pairing().submit(code, port)
    }

    companion object {
        /** Builds the view model on this phone's setup. */
        val Factory: ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                    SetupViewModel(
                        { scope -> SetupMonitor.of(app, scope) },
                        { SetupCoordinator.of(app).pairing },
                        { SetupCoordinator.of(app).autoSetup.actions },
                        { SetupCoordinator.of(app).notificationsAsked() },
                    )
                }
            }
    }
}

/**
 * Puts the diagnostics [text] on the clipboard, only there (AGENTS §6), marked sensitive from
 * Android 13 so the system does not show it in its clipboard preview.
 */
internal fun copyDiagnostics(
    context: Context,
    text: String,
) {
    val clip = ClipData.newPlainText(context.getString(R.string.setup_diagnostics_label), text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
