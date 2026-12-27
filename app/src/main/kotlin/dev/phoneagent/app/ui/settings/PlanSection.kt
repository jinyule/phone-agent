package dev.phoneagent.app.ui.settings

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.KeptSignIn
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.model.setup.PlanOutcome

/**
 * The ChatGPT part of the model settings: what using the plan means, signing in, the sign-ins kept
 * on this phone with what can be done with each, and choosing, testing and saving a model of a plan.
 * Every control but the one that cancels a sign-in is disabled while something is under way
 * ([PlanPage.busy]).
 */
@Composable
internal fun PlanSection(
    page: PlanPage,
    actions: PlanActions,
) {
    val enabled = !page.busy
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.plan_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.plan_explain))
        Button(onClick = { actions.signIn() }, enabled = enabled) { Text(stringResource(R.string.plan_sign_in)) }
        AttemptLine(page.run, actions)
        if (page.unlisted) Problem(stringResource(R.string.plan_unlisted))
        for (signIn in page.signIns.orEmpty()) SignInCard(signIn, signIn.ref == page.inUse, enabled, actions)
        page.choice?.let { ModelChoice(it, enabled, actions) }
        WorkLine(page.work)
        if (!page.signIns.isNullOrEmpty()) {
            TextButton(onClick = actions::openUsage, enabled = enabled) { Text(stringResource(R.string.plan_usage)) }
        }
    }
}

@Composable
private fun AttemptLine(
    run: SignInRun,
    actions: PlanActions,
) {
    when (run) {
        SignInRun.None -> {
            return
        }

        SignInRun.Working -> {
            Text(stringResource(R.string.plan_signing_in))
            OutlinedButton(onClick = actions::cancelSignIn) { Text(stringResource(R.string.plan_cancel)) }
        }

        is SignInRun.Ended -> {
            val text = stringResource(signInEndText(run.end))
            if (run.end.isGood) Text(text) else Problem(text)
            if (run.unfinishedConnection) Text(stringResource(R.string.plan_unfinished_connection))
        }
    }
}

@Composable
private fun SignInCard(
    signIn: KeptSignIn,
    inUse: Boolean,
    enabled: Boolean,
    actions: PlanActions,
) {
    var deleting by rememberSaveable(signIn.ref.value) { mutableStateOf(false) }
    val name = signIn.email ?: stringResource(R.string.plan_no_email)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            signIn.sinceMs?.let {
                val day = DateUtils.formatDateTime(LocalContext.current, it, DateUtils.FORMAT_SHOW_DATE)
                Text(stringResource(R.string.plan_since, day), style = MaterialTheme.typography.bodySmall)
            }
            val access = stringResource(accessText(signIn.access))
            if (signIn.access == PlanAccess.READY) Text(access) else Problem(access)
            if (inUse) Text(stringResource(R.string.plan_in_use))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (signIn.access == PlanAccess.READY) {
                    Button(onClick = { actions.listModels(signIn.ref) }, enabled = enabled) {
                        Text(stringResource(R.string.plan_choose_model))
                    }
                }
                signInAgainText(signIn.access)?.let {
                    OutlinedButton(onClick = { actions.signIn(signIn) }, enabled = enabled) { Text(stringResource(it)) }
                }
                if (signIn.access == PlanAccess.READY || signIn.access == PlanAccess.PLAN_OFF) {
                    OutlinedButton(onClick = { actions.end(signIn, delete = false) }, enabled = enabled) {
                        Text(stringResource(R.string.plan_sign_out))
                    }
                }
                TextButton(onClick = { deleting = true }, enabled = enabled) {
                    Text(stringResource(R.string.plan_delete))
                }
            }
        }
    }
    if (deleting) {
        DeleteDialog(name, onCancel = { deleting = false }) {
            deleting = false
            actions.end(signIn, delete = true)
        }
    }
}

/** Asks before a sign-in is deleted: the settings that use it go with it. */
@Composable
private fun DeleteDialog(
    name: String,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.plan_delete_title)) },
        text = { Text(stringResource(R.string.plan_delete_confirm, name)) },
        confirmButton = {
            TextButton(onClick = onDelete, modifier = Modifier.testTag(SettingsTags.PLAN_DELETE_CONFIRM)) {
                Text(stringResource(R.string.plan_delete))
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.plan_cancel)) } },
    )
}

@Composable
private fun ModelChoice(
    choice: PlanModelChoice,
    enabled: Boolean,
    actions: PlanActions,
) {
    Text(stringResource(R.string.plan_models), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (model in choice.models) {
            FilterChip(
                selected = model.id == choice.chosen?.id,
                onClick = { actions.choose(model) },
                label = { Text(model.name) },
                enabled = enabled,
            )
        }
    }
    val chosen = choice.chosen ?: return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // What ChatGPT says the model reads is saved whatever the switch says.
        Switch(
            checked = choice.readsImages,
            onCheckedChange = actions::readImages,
            enabled = enabled && chosen.readsImages != true,
            modifier = Modifier.testTag(SettingsTags.PLAN_IMAGES),
        )
        Text(stringResource(R.string.plan_reads_images))
    }
    Text(stringResource(R.string.plan_replaces))
    Button(
        onClick = actions::testAndSave,
        enabled = enabled,
        modifier = Modifier.testTag(SettingsTags.PLAN_TEST_AND_SAVE),
    ) { Text(stringResource(R.string.form_test_and_save)) }
}

@Composable
private fun WorkLine(work: PlanWork) {
    when (work) {
        PlanWork.Idle -> return
        PlanWork.Listing -> Text(stringResource(R.string.plan_listing))
        is PlanWork.Testing -> Text(stringResource(R.string.form_testing, work.model.name))
        PlanWork.Ending -> Text(stringResource(R.string.plan_ending))
        PlanWork.Opening -> Text(stringResource(R.string.plan_opening))
        is PlanWork.NoModels -> Problem(noModelsText(work))
        is PlanWork.Tested -> Tested(work.outcome)
        is PlanWork.Ended -> Ended(work.result)
        is PlanWork.PageNotOpened -> Problem(stringResource(notOpenedText(work.result)))
        PlanWork.Error -> Problem(stringResource(R.string.result_error))
    }
}

@Composable
private fun noModelsText(work: PlanWork.NoModels): String =
    work.kind?.let { stringResource(R.string.plan_list_failed, stringResource(kindText(it))) }
        ?: stringResource(R.string.plan_list_empty)

@Composable
private fun Tested(outcome: PlanOutcome) {
    when (outcome) {
        PlanOutcome.SettingsBroken -> {
            Problem(stringResource(R.string.result_settings_broken))
        }

        is PlanOutcome.NotSignedIn -> {
            Problem(stringResource(accessText(outcome.access)))
            Text(stringResource(R.string.result_nothing_saved))
        }

        PlanOutcome.SignInChanged -> {
            Problem(stringResource(R.string.plan_sign_in_changed))
        }

        is PlanOutcome.Failed -> {
            for (line in stepsOf(outcome.report)) StepRow(line)
            Text(stringResource(R.string.result_nothing_saved))
        }

        PlanOutcome.NotSaved -> {
            Problem(stringResource(R.string.result_not_saved_settings))
        }

        is PlanOutcome.Saved -> {
            Text(stringResource(R.string.plan_saved))
        }
    }
}

@Composable
private fun Ended(result: SignInEnded) {
    val text = stringResource(endedText(result))
    if (result.isGood) Text(text) else Problem(text)
}

@Composable
private fun Problem(text: String) = Text(text, color = MaterialTheme.colorScheme.error)
