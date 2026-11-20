package dev.phoneagent.app.ui.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.ModeReason
import dev.phoneagent.app.setup.PairingDigits
import dev.phoneagent.app.setup.SettingsLinks
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupMode
import dev.phoneagent.app.setup.SetupState
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.SetupView
import dev.phoneagent.app.setup.StepStatus
import dev.phoneagent.app.setup.StepView

/**
 * The setup page of [viewModel]: its buttons open system settings, retry a launch, copy the
 * diagnostics, start pairing or pair again (which also open the developer options) or agree to the
 * automatic steps; when not even the settings home opens, a toast asks the user to open the
 * settings themselves.
 * It reads the setup again whenever it comes back, from the system settings above all, and a
 * search for the pairing dialog goes on longer then.
 *
 * From Android 13, the first "pair" or "pair again" on this page without the notification
 * permission explains the pairing notification before the system asks for it (design §3.3); asked
 * or skipped, pairing then starts. A code typed on the page goes to the pairing.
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
    val pair = {
        viewModel.startPairing()
        if (!SettingsLinks.open(context, SetupAction.START_PAIRING)) unavailable(context)
    }
    // Asked once per page: after that, the panel says notifications are off, with their settings.
    var explanation by rememberSaveable { mutableStateOf(Explanation.DUE) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pair() }
    SetupScreen(
        state = state,
        copied = copied,
        onAction = { action ->
            if (!viewModel.handled(action)) {
                when {
                    action == SetupAction.COPY_DIAGNOSTICS -> {
                        copy()
                    }

                    action.pairs && explanation == Explanation.DUE && notificationsToAsk(context) != null -> {
                        explanation = Explanation.SHOWN
                    }

                    action.pairs -> {
                        pair()
                    }

                    !SettingsLinks.open(context, action) -> {
                        unavailable(context)
                    }
                }
            }
        },
        onCopy = { copy() },
        onPair = viewModel::submitPairing,
    )
    if (explanation == Explanation.SHOWN) {
        NotificationsAsk(
            onAsk = {
                explanation = Explanation.GIVEN
                // Granted meanwhile, there is nothing to ask.
                val ask = notificationsToAsk(context)
                if (ask != null) permission.launch(ask) else pair()
            },
            onSkip = {
                explanation = Explanation.GIVEN
                pair()
            },
        )
    }
}

/** Where the page stands with explaining the pairing notification: due, on screen, or given. */
private enum class Explanation { DUE, SHOWN, GIVEN }

/** Pairing, the first time or again: both go the same way. */
private val SetupAction.pairs: Boolean get() = this == SetupAction.START_PAIRING || this == SetupAction.RE_PAIR

/**
 * The notification permission pairing asks for first: from Android 13, until it is granted;
 * `null` when there is none to ask for.
 */
private fun notificationsToAsk(context: Context): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    val permission = Manifest.permission.POST_NOTIFICATIONS
    return permission.takeIf { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
}

/** Why the pairing wants a notification, before the system asks (design §3.3). Dismissed, it is skipped. */
@Composable
private fun NotificationsAsk(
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
 * what the user can do, under what the buttons do and, on a phone with the automatic steps
 * ([SetupView.automatic]), what the app changes itself once the user agreed; where tasks run; and
 * at the foot the page's own actions ([SetupView.pageActions]) and "copy diagnostics", [copied]
 * once done, in one row that wraps.
 * Above the steps, while the page asks for it ([SetupView.askAgreement]), what the automatic steps
 * do, with "start". The pairing step has the pairing panel while it is to do ([SetupView.pairing]);
 * a code typed there goes to [onPair], with the port typed or `null`.
 */
@Composable
internal fun SetupScreen(
    state: SetupState?,
    copied: Boolean,
    onAction: (SetupAction) -> Unit,
    onCopy: () -> Unit,
    onPair: (PairingDigits, Int?) -> Unit = { _, _ -> },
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
        item {
            Column(modifier = Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.setup_intro))
                if (view.automatic) Text(stringResource(R.string.setup_intro_automatic))
            }
        }
        if (view.askAgreement) item { Agreement(onAction) }
        items(view.steps.filter { it.status != StepStatus.NOT_NEEDED }, key = { it.step }) { step ->
            StepCard(step, current = step.step == view.current?.step, retrying = state.retrying, onAction) {
                if (step.step == SetupStep.PAIRING) view.pairing?.let { PairingPanel(it, onAction, onPair) }
            }
        }
        item { Mode(view) }
        item { PageActions(view.pageActions, copied, onAction, onCopy) }
    }
}

@Composable
private fun StepCard(
    view: StepView,
    current: Boolean,
    retrying: Boolean,
    onAction: (SetupAction) -> Unit,
    more: @Composable () -> Unit,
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
            more()
        }
    }
}

/** What the automatic steps do, and "start", which is the user's agreement to them (design §2.5). */
@Composable
private fun Agreement(onAction: (SetupAction) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().testTag(SetupTags.AGREEMENT)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.setup_agreement_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.setup_agreement_text), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { onAction(SetupAction.START_AUTO_SETUP) }, modifier = Modifier.testTag(SetupTags.AGREE)) {
                Text(stringResource(actionText(SetupAction.START_AUTO_SETUP)))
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

/** The page's own [actions] and "copy diagnostics", in one row that wraps rather than cuts a label. */
@Composable
private fun PageActions(
    actions: List<SetupAction>,
    copied: Boolean,
    onAction: (SetupAction) -> Unit,
    onCopy: () -> Unit,
) {
    Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.testTag(SetupTags.PAGE_ACTIONS),
        ) {
            actions.forEach { action ->
                OutlinedButton(onClick = { onAction(action) }, modifier = Modifier.testTag(SetupTags.page(action))) {
                    Text(stringResource(actionText(action)))
                }
            }
            OutlinedButton(onClick = onCopy, modifier = Modifier.testTag(SetupTags.COPY)) {
                Text(stringResource(R.string.setup_copy_diagnostics))
            }
        }
        if (copied) Text(stringResource(R.string.setup_diagnostics_copied), style = MaterialTheme.typography.bodySmall)
    }
}
