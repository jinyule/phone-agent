package dev.phoneagent.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.StartQuestion
import dev.phoneagent.app.task.StartTopic
import dev.phoneagent.app.task.SurfacePlan

/** That the task runs on the main display, in front of the user, and why when it was not chosen. */
@Composable
internal fun MainBanner(main: SurfacePlan.Main) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.main_banner), style = MaterialTheme.typography.bodyMedium)
            main.reason?.let { Text(stringResource(mainReasonText(it)), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/**
 * That the task runs unattended (`TaskView.unattended`): steps that need the user's confirmation
 * are refused at once, and it asks no questions and hands nothing over.
 */
@Composable
internal fun UnattendedBanner() {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Text(
            stringResource(R.string.chat_unattended),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(12.dp),
        )
    }
}

/** The question asked before the task starts, with a button for each answer it offers. */
@Composable
internal fun StartPrompt(
    question: StartQuestion,
    actions: ChatActions,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (question.ask.topic) {
                StartTopic.MAIN_DISPLAY -> {
                    Text(stringResource(R.string.start_main_title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.start_main_body), style = MaterialTheme.typography.bodyLarge)
                }
            }
            question.ask.reason?.let {
                Text(
                    stringResource(mainReasonText(it)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                question.ask.options.forEach { option ->
                    val answer = { actions.answerStart(question.id, option) }
                    if (option == StartOption.CONTINUE) {
                        Button(onClick = answer) { Text(stringResource(startOptionText(option))) }
                    } else {
                        OutlinedButton(onClick = answer) { Text(stringResource(startOptionText(option))) }
                    }
                }
            }
        }
    }
}
