package dev.phoneagent.app.ui.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phoneagent.app.R
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The names of the apps that [surfaces] says may still be muted on agent displays lost with their
 * helper ([HelperSurfaces.mutedOnLostDisplays]), as that changes: empty once a helper comes again.
 */
internal fun mutedApps(
    surfaces: HelperSurfaces,
    names: AppNames,
): Flow<List<String>> = surfaces.mutedOnLostDisplays.map(names::of)

/** That the apps [names] may still be muted, and what tries to bring their sound back; nothing when there are none. */
@Composable
internal fun MutedApps(names: List<String>) {
    if (names.isEmpty()) return
    val listed = names.joinToString(stringResource(R.string.muted_apps_separator))
    Text(
        stringResource(R.string.muted_apps, listed),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}
