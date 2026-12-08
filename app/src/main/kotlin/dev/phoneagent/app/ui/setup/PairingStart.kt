package dev.phoneagent.app.ui.setup

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.DeveloperOptionsRead
import dev.phoneagent.app.setup.SettingsLinks
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.pairingNotificationShows
import dev.phoneagent.app.setup.readDeveloperOptions

/**
 * Goes to pair from [context]: where the pairing notification can show, or [anyway], the search
 * starts and wireless debugging opens; else nothing opens and the pairing step asks to turn the
 * notification on. Whether it shows is read now: the facts may be from before the user came back
 * from the settings.
 */
internal fun goToPair(
    context: Context,
    viewModel: SetupViewModel,
    anyway: Boolean = false,
) {
    if (!anyway && !pairingNotificationShows(NotificationManagerCompat.from(context))) {
        viewModel.pairWithoutNotifications()
        return
    }
    viewModel.startPairing()
    if (!SettingsLinks.open(context, SetupAction.START_PAIRING)) unavailable(context)
}

/**
 * "Ask" in the explanation: the system asks for the notification permission, which [viewModel]
 * notes first; its answer goes to [permission]'s callback, which notes it again. Granted meanwhile,
 * there is nothing to ask, and the page goes on with [toPair].
 */
internal fun askNotifications(
    context: Context,
    viewModel: SetupViewModel,
    permission: ActivityResultLauncher<String>,
    toPair: () -> Unit,
) {
    val ask = notificationsToAsk(context)
    if (ask == null) {
        toPair()
        return
    }
    viewModel.notificationsAsked()
    permission.launch(ask)
}

/**
 * The system's question for the notification permission, on [viewModel]'s page: its answer notes
 * the question again, then goes on with [answered]. A note lost with the process before it was
 * written is so written once the answer comes, to the page made again.
 */
@Composable
internal fun rememberNotificationsQuestion(
    viewModel: SetupViewModel,
    answered: () -> Unit,
): ActivityResultLauncher<String> =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.notificationsAsked()
        answered()
    }

/**
 * "Pair" or "pair again" on the page, with the explanation at this stage; returns its stage after
 * the tap. Due and [explains] ([explainsFirst]): the explanation shows, and asks from there.
 * Due without it while the permission is still to ask, read as denied for good: the system is
 * asked anyway, once a page, as the user may only have dismissed its question. Denied for good, it
 * answers at once without asking, and its answer goes to pair, where the pairing step asks to turn
 * notifications on; dismissed, it asks again. Else the page goes to pair. It goes to pair with
 * [toPair], here and after the question.
 */
internal fun Explanation.pair(
    context: Context,
    viewModel: SetupViewModel,
    permission: ActivityResultLauncher<String>,
    explains: Boolean,
    toPair: () -> Unit,
): Explanation =
    when {
        this == Explanation.DUE && explains -> {
            Explanation.SHOWN
        }

        this == Explanation.DUE && notificationsToAsk(context) != null -> {
            askNotifications(context, viewModel, permission, toPair)
            Explanation.GIVEN
        }

        else -> {
            toPair()
            this
        }
    }

/** Where the page stands with explaining the pairing notification: due, on screen, or given. */
internal enum class Explanation { DUE, SHOWN, GIVEN }

/** Pairing, the first time or again: both go the same way. */
internal val SetupAction.pairs: Boolean get() = this == SetupAction.START_PAIRING || this == SetupAction.RE_PAIR

/**
 * Whether [this] action leads to the developer options: pairing (the first time, again, or in the
 * app), done in wireless debugging, which is in them, and opening them. With them off, the system
 * closes their page as soon as it opens.
 */
internal val SetupAction.needsDeveloperOptions: Boolean
    get() = pairs || this == SetupAction.PAIR_IN_APP || this == SetupAction.OPEN_DEVELOPER_OPTIONS

/**
 * Shows [DeveloperOptionsFirst] instead of [action] when it leads to the developer options
 * ([needsDeveloperOptions]) and they do not read on now ([readDeveloperOptions]; the facts may be
 * from before the user came back from the settings): off, their page would close at once, so
 * nothing pairs, is searched for or opens; unknown, the dialog's "continue" does [action], kept in
 * [unknownFor]. Returns whether it did.
 */
internal fun MutableState<Boolean>.askedFor(
    context: Context,
    action: SetupAction,
    unknownFor: MutableState<SetupAction?>,
): Boolean {
    val read = action.takeIf { it.needsDeveloperOptions }?.let { readDeveloperOptions(context.contentResolver) }
    if (read == null || read == DeveloperOptionsRead.ON) return false
    unknownFor.value = action.takeIf { read == DeveloperOptionsRead.UNKNOWN }
    value = true
    return true
}

/**
 * Shows [DeveloperOptionsFirst] instead of going on to pair, after the tap ([askedFor]) and the
 * notification question, when the developer options read off now: turned off meanwhile. Unknown
 * goes on, as the user went on from the dialog that said so. Returns whether it did.
 */
internal fun MutableState<Boolean>.askedIfOff(
    context: Context,
    unknownFor: MutableState<SetupAction?>,
): Boolean {
    val off = readDeveloperOptions(context.contentResolver) == DeveloperOptionsRead.OFF
    if (off) {
        unknownFor.value = null
        value = true
    }
    return off
}

/**
 * While [shown]: why an action that leads to the developer options did nothing. They read off: it
 * asks to turn them on. They read unknown, as from Android 17 the system may hide them, with the
 * action in [unknownFor]: it says so, and "continue" has [go] do the action. Its button opens About
 * phone, where they are turned on; either way it goes.
 */
@Composable
internal fun DeveloperOptionsFirst(
    shown: MutableState<Boolean>,
    unknownFor: MutableState<SetupAction?>,
    go: (SetupAction) -> Unit,
) {
    if (!shown.value) return
    val context = LocalContext.current
    val unknown = unknownFor.value
    val close = {
        shown.value = false
        unknownFor.value = null
    }
    val offTitle = R.string.setup_developer_options_first_title
    val offText = R.string.setup_developer_options_first_text
    val title = if (unknown == null) offTitle else R.string.setup_developer_options_unknown_title
    val text = if (unknown == null) offText else R.string.setup_developer_options_unknown_text
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(text)) },
        confirmButton = {
            val open = {
                close()
                if (!SettingsLinks.open(context, SetupAction.OPEN_DEVICE_INFO)) unavailable(context)
            }
            TextButton(onClick = open, modifier = Modifier.testTag(SetupTags.DEVELOPER_OPTIONS_OPEN)) {
                Text(stringResource(R.string.setup_action_device_info))
            }
        },
        dismissButton = {
            TextButton(onClick = close, modifier = Modifier.testTag(SetupTags.DEVELOPER_OPTIONS_CANCEL)) {
                Text(stringResource(R.string.setup_developer_options_first_cancel))
            }
            if (unknown != null) {
                val goOn = {
                    close()
                    go(unknown)
                }
                TextButton(onClick = goOn, modifier = Modifier.testTag(SetupTags.DEVELOPER_OPTIONS_CONTINUE)) {
                    Text(stringResource(R.string.setup_developer_options_continue))
                }
            }
        },
    )
}

/**
 * The notification permission pairing asks for first: from Android 13, until it is granted;
 * `null` when there is none to ask for.
 */
internal fun notificationsToAsk(context: Context): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    val permission = Manifest.permission.POST_NOTIFICATIONS
    return permission.takeIf { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
}

/**
 * Whether "pair" explains the pairing notification before the system asks for its permission:
 * while there is one to ask for ([notificationsToAsk]), unless the user denied it for good, as the
 * system would not ask again: the setup page had it asked before ([asked]) and [activity] has no
 * rationale to show. A question the user only dismissed, and a permission revoked in the settings,
 * read the same way: [Explanation.pair] has the system asked anyway, once, and goes on with its
 * answer. Without an activity, it explains.
 */
internal fun explainsFirst(
    context: Context,
    activity: Activity?,
    asked: Boolean,
): Boolean {
    val permission = notificationsToAsk(context) ?: return false
    return !asked || activity?.shouldShowRequestPermissionRationale(permission) != false
}

/** Why the pairing wants a notification, before the system asks (design §3.3). Dismissed, it is skipped. */
@Composable
internal fun NotificationsAsk(
    onAsk: () -> Unit,
    onSkip: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text(stringResource(R.string.setup_notifications_title)) },
        text = { Text(stringResource(R.string.setup_notifications_text)) },
        confirmButton = {
            TextButton(onClick = onAsk, modifier = Modifier.testTag(SetupTags.NOTIFICATIONS_ASK)) {
                Text(stringResource(R.string.setup_notifications_ask))
            }
        },
        dismissButton = {
            TextButton(onClick = onSkip, modifier = Modifier.testTag(SetupTags.NOTIFICATIONS_SKIP)) {
                Text(stringResource(R.string.setup_notifications_skip))
            }
        },
    )
}

/** Asks the user to open the settings themselves: not even the settings home opened. */
internal fun unavailable(context: Context) {
    Toast.makeText(context, R.string.setup_settings_unavailable, Toast.LENGTH_LONG).show()
}
