package dev.phoneagent.app.ui.setup

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.ModeReason
import dev.phoneagent.app.setup.SettingsLinks
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupMode
import dev.phoneagent.app.setup.SetupState
import dev.phoneagent.app.setup.SetupView
import dev.phoneagent.app.setup.StepStatus
import dev.phoneagent.app.setup.StepView

/**
 * The setup page of [viewModel]: its buttons open system settings, retry a launch, copy the
 * diagnostics or start pairing (which also opens the developer options); when not even the
 * settings home opens, a toast asks the user to open the settings themselves.
 * It reads the setup again whenever it comes back, from the system settings above all, and a
 * search for the pairing dialog goes on longer then.
 */
@Composable
internal fun SetupDestination(viewModel: SetupViewModel) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
        viewModel.pairingBack()
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var copied by rememberSaveable { mutableStateOf(false) }
    val copy = {
        viewModel.diagnostics()?.let { text ->
            copyDiagnostics(context, text)
            copied = true
        }
    }
    SetupScreen(
        state = state,
        copied = copied,
        onAction = { action ->
            when {
                action == SetupAction.RETRY_LAUNCH -> {
                    viewModel.retry()
                }

                action == SetupAction.COPY_DIAGNOSTICS -> {
                    copy()
                }

                action == SetupAction.START_PAIRING -> {
                    viewModel.startPairing()
                    if (!SettingsLinks.open(context, action)) unavailable(context)
                }

                !SettingsLinks.open(context, action) -> {
                    unavailable(context)
                }
            }
        },
        onCopy = { copy() },
    )
}

/** Asks the user to open the settings themselves: not even the settings home opened. */
private fun unavailable(context: Context) {
    Toast.makeText(context, R.string.setup_settings_unavailable, Toast.LENGTH_LONG).show()
}

/**
 * On the chat while the setup of [viewModel] is not done: the step that holds it up; a tap is
 * [onOpen]. Nothing shows once it is done, or before the first read.
 */
@Composable
internal fun SetupBanner(
    viewModel: SetupViewModel,
    onOpen: () -> Unit,
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    val state by viewModel.state.collectAsStateWithLifecycle()
    SetupBanner(state, onOpen)
}

@Composable
internal fun SetupBanner(
    state: SetupState?,
    onOpen: () -> Unit,
) {
    val current = state?.view?.current ?: return
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).testTag(SetupTags.BANNER),
    ) {
        Text(
            stringResource(R.string.setup_banner, stringResource(stepTitle(current.step))),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

/**
 * The setup as a list of the steps this phone needs, each with where it stands, what is wrong and
 * what the user can do; where tasks run; and "copy diagnostics", [copied] once done.
 */
@Composable
internal fun SetupScreen(
    state: SetupState?,
    copied: Boolean,
    onAction: (SetupAction) -> Unit,
    onCopy: () -> Unit,
) {
    if (state == null) {
        Text(stringResource(R.string.setup_loading), modifier = Modifier.padding(16.dp))
        return
    }
    val view = state.view
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag(SetupTags.LIST),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Text(stringResource(R.string.setup_intro), modifier = Modifier.padding(top = 16.dp)) }
        items(view.steps.filter { it.status != StepStatus.NOT_NEEDED }, key = { it.step }) { step ->
            StepCard(step, current = step.step == view.current?.step, retrying = state.retrying, onAction)
        }
        item { Mode(view) }
        item { Copy(copied, onCopy) }
    }
}

@Composable
private fun StepCard(
    view: StepView,
    current: Boolean,
    retrying: Boolean,
    onAction: (SetupAction) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().testTag(SetupTags.step(view.step))) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(stepTitle(view.step)),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                statusText(view.status)?.let { Text(stringResource(it), style = MaterialTheme.typography.labelMedium) }
            }
            view.issue?.let { Text(stringResource(issueText(it)), style = MaterialTheme.typography.bodyMedium) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                view.actions.forEach { action ->
                    val busy = action == SetupAction.RETRY_LAUNCH && retrying
                    val label = if (busy) R.string.setup_retrying else actionText(action)
                    val tag = Modifier.testTag(SetupTags.action(view.step, action))
                    if (current) {
                        Button(onClick = { onAction(action) }, enabled = !busy, modifier = tag) {
                            Text(stringResource(label))
                        }
                    } else {
                        OutlinedButton(onClick = { onAction(action) }, enabled = !busy, modifier = tag) {
                            Text(stringResource(label))
                        }
                    }
                }
            }
        }
    }
}

/** Where tasks run, said only when it is settled: the background screen, or why not. */
@Composable
private fun Mode(view: SetupView) {
    val settled = view.mode == SetupMode.BACKGROUND_SCREEN || view.modeReason != null
    if (!settled) return
    Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(modeText(view.mode)), style = MaterialTheme.typography.bodyMedium)
        if (view.modeReason == ModeReason.API_TOO_OLD) {
            Text(stringResource(R.string.setup_mode_reason_api_too_old), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Copy(
    copied: Boolean,
    onCopy: () -> Unit,
) {
    Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = onCopy, modifier = Modifier.testTag(SetupTags.COPY)) {
            Text(stringResource(R.string.setup_copy_diagnostics))
        }
        if (copied) Text(stringResource(R.string.setup_diagnostics_copied), style = MaterialTheme.typography.bodySmall)
    }
}
