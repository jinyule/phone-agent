package dev.phoneagent.app.ui.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.SettingsLinks
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.pairingNotificationShows

/**
 * Goes to pair from [context]: where the pairing notification can show, or [anyway], the search
 * starts and wireless debugging opens; else nothing opens and the pairing step asks to turn the
 * notification on (decisions 11-21 02:4x). Whether it shows is read now: the facts may be from
 * before the user came back from the settings.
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

/** Where the page stands with explaining the pairing notification: due, on screen, or given. */
internal enum class Explanation { DUE, SHOWN, GIVEN }

/** Pairing, the first time or again: both go the same way. */
internal val SetupAction.pairs: Boolean get() = this == SetupAction.START_PAIRING || this == SetupAction.RE_PAIR

/**
 * The notification permission pairing asks for first: from Android 13, until it is granted;
 * `null` when there is none to ask for.
 */
internal fun notificationsToAsk(context: Context): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    val permission = Manifest.permission.POST_NOTIFICATIONS
    return permission.takeIf { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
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
