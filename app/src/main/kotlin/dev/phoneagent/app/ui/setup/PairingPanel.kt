package dev.phoneagent.app.ui.setup

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.PairingInput
import dev.phoneagent.app.setup.PairingView
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupIssue
import dev.phoneagent.app.setup.SetupStep

/**
 * The pairing panel (design §3.3, §3.4, §3.5): where to find the code, what keeps the notification
 * from showing ([PairingView.notice]), and a box for the code and the port of the dialog. The code
 * is held here only, in [remember] (not saved state), and goes once sent; what is no code, or no
 * port, is said under the boxes and not sent.
 */
@Composable
internal fun PairingPanel(
    view: PairingView,
    onAction: (SetupAction) -> Unit,
    onPair: (PairingDigits, Int?) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf<Int?>(null) }
    Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.setup_pairing_hint), style = MaterialTheme.typography.bodyMedium)
        view.notice?.let { PairingNotice(it, view.noticeActions, onAction) }
        // A password field: the keyboard learns nothing of it.
        PairingField(code, R.string.setup_pairing_code, KeyboardType.NumberPassword, SetupTags.PAIRING_CODE) {
            code = it
            wrong = null
        }
        PairingField(port, R.string.setup_pairing_port, KeyboardType.Number, SetupTags.PAIRING_PORT) {
            port = it
            wrong = null
        }
        wrong?.let {
            Text(
                stringResource(it),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(SetupTags.PAIRING_WRONG),
            )
        }
        Button(
            onClick = {
                val digits = PairingInput.code(code)
                val at = if (port.isBlank()) null else PairingInput.port(port)
                when {
                    digits == null -> {
                        wrong = issueText(SetupIssue.PAIRING_CODE_INVALID)
                    }

                    port.isNotBlank() && at == null -> {
                        wrong = R.string.setup_pairing_port_invalid
                    }

                    else -> {
                        code = ""
                        onPair(digits, at)
                    }
                }
            },
            enabled = !view.busy,
            modifier = Modifier.testTag(SetupTags.PAIRING_SUBMIT),
        ) {
            Text(stringResource(if (view.busy) R.string.pairing_in_progress else R.string.setup_pairing_submit))
        }
        Text(stringResource(R.string.setup_pairing_privacy), style = MaterialTheme.typography.bodySmall)
    }
}

/** What keeps the pairing notification from showing, with what to do about it. */
@Composable
private fun PairingNotice(
    notice: SetupIssue,
    actions: List<SetupAction>,
    onAction: (SetupAction) -> Unit,
) {
    Text(stringResource(issueText(notice)), style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        actions.forEach { action ->
            OutlinedButton(
                onClick = { onAction(action) },
                modifier = Modifier.testTag(SetupTags.action(SetupStep.PAIRING, action)),
            ) {
                Text(stringResource(actionText(action)))
            }
        }
    }
}

/** One box of the pairing panel: [value], typed with a keyboard of [type], with no autocorrect. */
@Composable
private fun PairingField(
    value: String,
    @StringRes label: Int,
    type: KeyboardType,
    tag: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}
