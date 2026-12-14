package dev.phoneagent.app.ui.settings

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
import dev.phoneagent.app.model.setup.SaveFailure
import dev.phoneagent.app.model.setup.SetupOutcome

/**
 * After a "test and save" whose key was not stored because the Keystore key that sealed the saved
 * keys reads as missing ([SaveFailure.SEALING_KEY_MISSING]), and only then: what clearing the saved
 * API keys does, and a button for it. The button asks first; only the confirmation clears
 * ([SettingsActions.clearKeys]), cancelling does nothing.
 */
@Composable
internal fun ClearKeysOffer(
    run: RunState,
    actions: SettingsActions,
) {
    val outcome = (run as? RunState.Done)?.outcome as? SetupOutcome.NotSaved
    if (outcome?.what != SaveFailure.SEALING_KEY_MISSING) return
    var confirming by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(R.string.settings_clear_keys_explain))
    OutlinedButton(onClick = { confirming = true }) { Text(stringResource(R.string.settings_clear_keys)) }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.settings_clear_keys_title)) },
            text = { Text(stringResource(R.string.settings_clear_keys_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        actions.clearKeys()
                    },
                    modifier = Modifier.testTag(SettingsTags.CLEAR_KEYS_CONFIRM),
                ) { Text(stringResource(R.string.settings_clear_keys_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) {
                    Text(stringResource(R.string.settings_clear_keys_cancel))
                }
            },
        )
    }
}
