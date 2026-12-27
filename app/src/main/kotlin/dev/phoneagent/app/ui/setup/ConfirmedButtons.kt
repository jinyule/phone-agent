package dev.phoneagent.app.ui.setup

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.pairedAs

/**
 * "Unpair", which first says what that stops and what it leaves to the user: only the dialog's own
 * button is [onUnpair]. While the app unpairs ([busy]) it says so and takes no taps.
 */
@Composable
internal fun UnpairButton(
    busy: Boolean,
    onUnpair: () -> Unit,
) {
    ConfirmedButton(
        action = SetupAction.UNPAIR,
        title = stringResource(R.string.setup_unpair_title),
        text = stringResource(R.string.setup_unpair_text, pairedAs()),
        underWay = if (busy) stringResource(R.string.setup_unpairing) else null,
        onConfirmed = onUnpair,
    )
}

/**
 * "Stop automatic setup", which first says what that ends and what stays as it is, the helper that
 * runs among it: only the dialog's own button is [onStop].
 */
@Composable
internal fun StopAutoSetupButton(onStop: () -> Unit) {
    ConfirmedButton(
        action = SetupAction.STOP_AUTO_SETUP,
        title = stringResource(R.string.setup_stop_auto_setup_title),
        text = stringResource(R.string.setup_stop_auto_setup_text),
        underWay = null,
        onConfirmed = onStop,
    )
}

/**
 * One of the page's own actions that asks first, with [title] and [text]: its button only opens the
 * dialog, whose own button, named the same, is [onConfirmed]. [underWay], while the app is at it,
 * is what the button says instead, taking no taps.
 */
@Composable
private fun ConfirmedButton(
    action: SetupAction,
    title: String,
    text: String,
    underWay: String?,
    onConfirmed: () -> Unit,
) {
    var asking by rememberSaveable { mutableStateOf(false) }
    val name = stringResource(actionText(action))
    OutlinedButton(
        onClick = { asking = true },
        enabled = underWay == null,
        modifier = Modifier.testTag(SetupTags.page(action)),
    ) {
        Text(underWay ?: name)
    }
    if (!asking) return
    AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(
                onClick = {
                    asking = false
                    onConfirmed()
                },
                modifier = Modifier.testTag(SetupTags.CONFIRM),
            ) {
                Text(name)
            }
        },
        dismissButton = {
            TextButton(onClick = { asking = false }, modifier = Modifier.testTag(SetupTags.CONFIRM_CANCEL)) {
                Text(stringResource(R.string.setup_confirm_cancel))
            }
        },
    )
}
