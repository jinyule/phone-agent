package dev.phoneagent.app.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.task.TaskPrefs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The user's choice to have tasks run on the main display, in front of them, even when the
 * background screen can be had ([TaskPrefs.onMain]). It is read on [io], and the switch takes taps
 * once it shows what was read; a tap saves the choice at once, in order, the preferences writing
 * it to disk in the background. A change applies to the next task.
 */
@Composable
internal fun RunInFront(io: CoroutineDispatcher = Dispatchers.IO) {
    val context = LocalContext.current
    val prefs = remember(context) { TaskPrefs(context) }
    var onMain by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(prefs) { onMain = withContext(io) { prefs.onMain } }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.run_in_front), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.run_in_front_hint), style = MaterialTheme.typography.bodySmall)
        }
        Switch(
            checked = onMain == true,
            onCheckedChange = { checked ->
                onMain = checked
                prefs.onMain = checked
            },
            enabled = onMain != null,
            modifier = Modifier.testTag(SetupTags.RUN_IN_FRONT),
        )
    }
}
