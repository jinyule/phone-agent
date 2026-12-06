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
import kotlinx.coroutines.flow.combine

/**
 * What [surfaces] says of the apps' sound, as that changes: the names of the apps that may still be
 * muted, on agent displays lost with their helper ([HelperSurfaces.mutedOnLostDisplays]) or after a
 * release that could not unmute them ([HelperSurfaces.mutedAfterRelease]), empty once another helper
 * comes; and whether the system dropped a mute of the helper's ([HelperSurfaces.muteUnavailable]),
 * which stays for the process.
 */
internal fun mutedApps(
    surfaces: HelperSurfaces,
    names: AppNames,
): Flow<MuteHint> =
    combine(surfaces.mutedOnLostDisplays, surfaces.mutedAfterRelease, surfaces.muteUnavailable) { lost, released, off ->
        MuteHint(names.of(lost + released), off)
    }

/**
 * One line: that the apps of [hint] may still be muted, and what tries to bring their sound back;
 * then, when this phone does not let the enhanced service mute apps, that the apps on the background
 * screen can be heard. Nothing when neither is so.
 */
@Composable
internal fun MutedApps(hint: MuteHint) {
    val listed = hint.names.joinToString(stringResource(R.string.muted_apps_separator))
    val parts =
        listOfNotNull(
            stringResource(R.string.muted_apps, listed).takeIf { hint.names.isNotEmpty() },
            stringResource(R.string.mute_unavailable).takeIf { hint.unavailable },
        )
    if (parts.isEmpty()) return
    Text(
        parts.joinToString(stringResource(R.string.mute_hint_separator)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}
