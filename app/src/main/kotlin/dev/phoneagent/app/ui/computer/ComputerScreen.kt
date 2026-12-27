package dev.phoneagent.app.ui.computer

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.phoneagent.app.R
import dev.phoneagent.app.server.Confirm
import dev.phoneagent.app.server.Pairing
import dev.phoneagent.app.server.ServerCounts
import dev.phoneagent.app.server.ServerState
import dev.phoneagent.app.server.ToolServerSettings
import dev.phoneagent.app.ui.copySensitive

/**
 * The computer page: the MCP server's switch with what turning it on allows, what the server does,
 * its settings (port, confirmations, screenshots), the pairing, and the connections it did not
 * serve. Settings that cannot be read show only a reset. A token made on the phone is shown once,
 * in a dialog the system keeps out of screenshots and screen recordings; it is copied only with
 * the dialog's button, marked sensitive ([copySensitive]).
 */
@Composable
internal fun ComputerScreen(
    page: ComputerPage,
    actions: ComputerActions,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.computer_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.computer_risk))
        val stored = page.stored
        val settings = stored?.settings
        when {
            stored == null -> Text(stringResource(R.string.computer_loading))
            settings == null -> BrokenSettings(actions)
            else -> ServerSettings(settings, page, actions)
        }
        PauseNotes(page, actions)
        if (stored != null) {
            HorizontalDivider()
            PairingSection(stored.pairing is Pairing.Paired, actions)
        }
        Counts(page.counts)
        page.problem?.let {
            Text(stringResource(problemText(it)), color = MaterialTheme.colorScheme.error)
        }
    }
    page.token?.let { TokenDialog(it, actions) }
}

/**
 * That the computer is still paused while the server does not listen (the setting off, the port
 * taken, no computer paired, the settings unreadable), with Allow again; listening, the server's
 * status says it ([ServerStatus]). Then that the pause could not be saved, when it could not.
 */
@Composable
private fun PauseNotes(
    page: ComputerPage,
    actions: ComputerActions,
) {
    if (page.paused && page.server !is ServerState.Listening) {
        Text(stringResource(R.string.toolserver_still_paused), modifier = Modifier.testTag(ComputerTags.STILL_PAUSED))
        Button(onClick = actions::allow) { Text(stringResource(R.string.toolserver_allow)) }
    }
    if (page.pauseUnsaved) {
        Text(
            stringResource(R.string.computer_pause_unsaved),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag(ComputerTags.PAUSE_UNSAVED),
        )
    }
}

@Composable
private fun BrokenSettings(actions: ComputerActions) {
    Text(stringResource(R.string.toolserver_settings_broken), color = MaterialTheme.colorScheme.error)
    Button(onClick = actions::reset) { Text(stringResource(R.string.computer_reset)) }
}

@Composable
private fun ServerSettings(
    settings: ToolServerSettings,
    page: ComputerPage,
    actions: ComputerActions,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.computer_switch), modifier = Modifier.weight(1f))
        Switch(
            checked = settings.enabled,
            onCheckedChange = actions::turn,
            modifier = Modifier.testTag(ComputerTags.SWITCH),
        )
    }
    ServerStatus(page.server, settings.enabled, actions)
    PortField(settings.port, actions)
    Text(stringResource(R.string.computer_confirm))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = settings.confirm == Confirm.ON_PHONE,
            onClick = { actions.chooseConfirm(Confirm.ON_PHONE) },
            label = { Text(stringResource(R.string.computer_confirm_wait)) },
        )
        FilterChip(
            selected = settings.confirm == Confirm.REFUSE,
            onClick = { actions.chooseConfirm(Confirm.REFUSE) },
            label = { Text(stringResource(R.string.computer_confirm_refuse)) },
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.computer_screenshots), modifier = Modifier.weight(1f))
        Switch(
            checked = settings.screenshots,
            onCheckedChange = actions::chooseScreenshots,
            modifier = Modifier.testTag(ComputerTags.SCREENSHOTS),
        )
    }
}

@Composable
private fun ServerStatus(
    server: ServerState,
    enabled: Boolean,
    actions: ComputerActions,
) {
    val text =
        when (server) {
            ServerState.Starting -> {
                stringResource(if (enabled) R.string.toolserver_starting else R.string.computer_off)
            }

            ServerState.Off -> {
                stringResource(R.string.computer_off)
            }

            ServerState.SettingsBroken -> {
                stringResource(R.string.toolserver_settings_broken)
            }

            ServerState.Unpaired -> {
                stringResource(R.string.toolserver_unpaired)
            }

            is ServerState.PortTaken -> {
                stringResource(R.string.toolserver_port_taken, server.port)
            }

            is ServerState.Listening -> {
                if (server.paused) {
                    stringResource(R.string.toolserver_paused, server.port)
                } else {
                    stringResource(R.string.toolserver_listening, server.port)
                }
            }
        }
    Text(text, modifier = Modifier.testTag(ComputerTags.STATUS))
    if (server is ServerState.Listening && server.paused) {
        Button(onClick = actions::allow) { Text(stringResource(R.string.toolserver_allow)) }
    }
}

@Composable
private fun PortField(
    port: Int,
    actions: ComputerActions,
) {
    var typed by rememberSaveable(port) { mutableStateOf(port.toString()) }
    OutlinedTextField(
        value = typed,
        onValueChange = { typed = it },
        label = { Text(stringResource(R.string.computer_port)) },
        supportingText = { Text(stringResource(R.string.computer_port_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().testTag(ComputerTags.PORT),
    )
    OutlinedButton(onClick = { actions.choosePort(typed) }, enabled = typed != port.toString()) {
        Text(stringResource(R.string.computer_port_use))
    }
}

@Composable
private fun PairingSection(
    paired: Boolean,
    actions: ComputerActions,
) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(if (paired) R.string.computer_paired else R.string.computer_unpaired_how))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { if (paired) confirming = true else actions.newToken() }) {
            Text(stringResource(R.string.computer_new_token))
        }
        if (paired) {
            OutlinedButton(onClick = actions::unpair) { Text(stringResource(R.string.computer_unpair)) }
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            text = { Text(stringResource(R.string.computer_new_token_replaces)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        actions.newToken()
                    },
                    modifier = Modifier.testTag(ComputerTags.REPLACE),
                ) { Text(stringResource(R.string.computer_new_token)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.computer_cancel)) }
            },
        )
    }
}

@Composable
private fun TokenDialog(
    token: String,
    actions: ComputerActions,
) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.computer_token_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.computer_token_once))
                // Not selectable: a copy made through text selection would not be marked sensitive.
                Text(token, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag(ComputerTags.TOKEN))
            }
        },
        confirmButton = {
            TextButton(onClick = actions::tokenSeen) { Text(stringResource(R.string.computer_token_done)) }
        },
        dismissButton = {
            val context = LocalContext.current
            val label = stringResource(R.string.computer_token_title)
            TextButton(onClick = { copySensitive(context, label, token) }) {
                Text(stringResource(R.string.computer_token_copy))
            }
        },
        properties =
            DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
                securePolicy = SecureFlagPolicy.SecureOn,
            ),
    )
}

@Composable
private fun Counts(counts: ServerCounts) {
    if (counts == ServerCounts()) return
    Text(
        stringResource(R.string.computer_counts, counts.turnedAway, counts.dropped, counts.acceptFailed),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag(ComputerTags.COUNTS),
    )
}

@StringRes
private fun problemText(problem: ComputerProblem): Int =
    when (problem) {
        ComputerProblem.PORT -> R.string.computer_port_invalid
        ComputerProblem.STORAGE -> R.string.computer_storage
    }

/** Test tags of the page's controls. */
internal object ComputerTags {
    const val SWITCH = "computer.switch"
    const val SCREENSHOTS = "computer.screenshots"
    const val STATUS = "computer.status"
    const val PORT = "computer.port"
    const val TOKEN = "computer.token"
    const val REPLACE = "computer.replace"
    const val COUNTS = "computer.counts"
    const val STILL_PAUSED = "computer.still_paused"
    const val PAUSE_UNSAVED = "computer.pause_unsaved"
}
