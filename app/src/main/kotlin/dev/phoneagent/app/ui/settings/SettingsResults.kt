package dev.phoneagent.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.model.ResetLeftover
import dev.phoneagent.app.model.setup.FormProblem
import dev.phoneagent.app.model.setup.ModelCheck
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.setup.ShortWindow
import dev.phoneagent.app.model.setup.TrialProblem

/**
 * The last "test and save": what is being checked, or each model's steps and whether it was saved;
 * or what the last clear of the saved API keys left.
 */
@Composable
internal fun RunResult(run: RunState) {
    when (run) {
        RunState.Idle -> {
            return
        }

        is RunState.Testing -> {
            run.model?.let { Text(stringResource(R.string.form_testing, it.value)) }
        }

        is RunState.Done -> {
            Outcome(run.outcome)
        }

        RunState.ClearingKeys -> {
            return
        }

        RunState.Error -> {
            Text(stringResource(R.string.result_error), color = MaterialTheme.colorScheme.error)
        }

        is RunState.ResetLeft -> {
            ResetLeftovers(run)
        }

        is RunState.KeysCleared -> {
            if (ResetLeftover.KEYS in run.left) {
                Text(stringResource(R.string.keys_cleared_left), color = MaterialTheme.colorScheme.error)
            } else {
                Text(stringResource(R.string.keys_cleared))
            }
        }
    }
}

/** What the last reset could not delete, one line each. */
@Composable
internal fun ResetLeftovers(run: RunState.ResetLeft) {
    for (left in ResetLeftover.entries.filter { it in run.left }) {
        Text(stringResource(resetLeftText(left)), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun Outcome(outcome: SetupOutcome) {
    when (outcome) {
        is SetupOutcome.Invalid -> {
            val floor = outcome.contextFloor
            for (problem in outcome.problems) {
                // The one problem with a number: the threshold the check compared the window with.
                val text =
                    if (problem == FormProblem.CONTEXT_BELOW_COMPACTION && floor != null) {
                        stringResource(problemText(problem), floor - 1)
                    } else {
                        stringResource(problemText(problem))
                    }
                Text(text, color = MaterialTheme.colorScheme.error)
            }
        }

        is SetupOutcome.Failed -> {
            Checks(outcome.checks)
            Text(stringResource(R.string.result_nothing_saved))
        }

        is SetupOutcome.NotSaved -> {
            Checks(outcome.checks)
            Text(stringResource(saveFailureText(outcome.what)), color = MaterialTheme.colorScheme.error)
        }

        is SetupOutcome.Saved -> {
            Checks(outcome.checks)
            Text(stringResource(R.string.result_saved))
        }

        SetupOutcome.SettingsBroken -> {
            Text(stringResource(R.string.result_settings_broken), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun Checks(checks: List<ModelCheck>) {
    for (check in checks) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.result_model, check.model.value),
                    style = MaterialTheme.typography.titleSmall,
                )
                for (line in stepsOf(check.result)) StepRow(line)
            }
        }
    }
}

@Composable
internal fun StepRow(line: StepLine) {
    val color =
        if (line.state ==
            StepState.FAILED
        ) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurface
        }
    Text(
        stringResource(
            R.string.result_step_line,
            stringResource(stepText(line.step)),
            stringResource(stateText(line.state)),
        ),
        color = color,
    )
    line.note?.let { Text(stringResource(it)) }
    line.kind?.let { Text(stringResource(it), color = color) }
    line.pastLimit?.let { past ->
        val size = sizeText(past.bytes)
        Text(stringResource(pastLimitText(past.limit), stringResource(size.text, size.count)), color = color)
    }
    line.reason?.let { Text(stringResource(it), color = color) }
    line.trial?.let { Text(trialText(it), color = color) }
    line.window?.let { Text(windowText(it), color = color) }
    line.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/** What [window] says in the screen's language: with both numbers, or with neither when core left one out. */
@Composable
private fun windowText(window: ShortWindow): String {
    val listed = window.listed
    val floor = window.floor
    return if (listed != null && floor != null) {
        stringResource(R.string.result_window_below_floor, window.model.value, listed, floor)
    } else {
        stringResource(R.string.result_window_below_floor_hidden, window.model.value)
    }
}

/** What [problem] says in the screen's language, with its stop reason or text length. */
@Composable
private fun trialText(problem: TrialProblem): String =
    when (problem) {
        is TrialProblem.NotFinished -> stringResource(R.string.trial_not_finished, problem.stop.name)
        is TrialProblem.NoToolCall -> stringResource(R.string.trial_no_tool_call, problem.textChars)
        TrialProblem.WrittenAsText -> stringResource(R.string.trial_written_as_text)
        TrialProblem.WrongArguments -> stringResource(R.string.trial_wrong_arguments)
    }
