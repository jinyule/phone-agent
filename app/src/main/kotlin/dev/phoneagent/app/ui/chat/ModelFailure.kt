package dev.phoneagent.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.ui.settings.kindText

/** A turn the model request's failure ended: what failed and what the user can do. */
@Composable
internal fun ModelFailure(
    failure: ChatEntry.ModelFailed,
    onModels: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            stringResource(R.string.chat_model_failed),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.error,
        )
        Text(stringResource(kindText(failure.kind)), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(failureHintText(failure.kind)), style = MaterialTheme.typography.bodySmall)
        if (failureOpensModels(failure.kind)) {
            TextButton(onClick = onModels) { Text(stringResource(R.string.chat_open_models)) }
        }
    }
}
