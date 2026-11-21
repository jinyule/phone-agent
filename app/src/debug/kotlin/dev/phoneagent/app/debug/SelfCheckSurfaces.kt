package dev.phoneagent.app.debug

import android.content.Context
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.core.ids.TaskId

/**
 * The app's agent displays ([AppSurfaces]) for a self-check step that makes a display, the
 * self-check's own tasks being [own]: `null`, the step stopped as `busy`, while another task (one
 * the user started) holds a display. The self-checks share the app's displays and their limit;
 * they must not take a task's display or move its apps.
 */
internal fun SelfCheckSteps.freeSurfaces(
    context: Context,
    own: Set<TaskId>,
): HelperSurfaces? {
    val surfaces = AppSurfaces.of(context)
    val others = surfaces.holders - own
    if (others.isEmpty()) return surfaces
    stop("busy", "${others.size} task(s) hold an agent display; run this once none does")
    return null
}
