package dev.phoneagent.app.adapters.surface

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.UiAction

/**
 * [ScreenPort.act] with [ActionCheck.UNCHECKED], for the tests here that do not check how an action
 * is judged again before it is made; those that do pass their own check.
 */
internal suspend fun ScreenPort.act(
    action: UiAction,
    on: SnapshotId?,
    judged: SnapshotId?,
): ActionOutcome = act(action, on, judged, ActionCheck.UNCHECKED)
