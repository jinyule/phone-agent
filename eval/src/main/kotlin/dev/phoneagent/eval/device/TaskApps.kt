package dev.phoneagent.eval.device

import dev.phoneagent.eval.task.CLOCK
import dev.phoneagent.eval.task.CONTACTS
import dev.phoneagent.eval.task.DeviceProfile
import dev.phoneagent.eval.task.Task

/**
 * The packages of [task]'s apps on [profile]'s device, the only ones the harness force-stops
 * ([packages]) or clears ([cleared]: the clock and contacts apps, design §5.5). [ForceStop],
 * [PmClear] and [GrantNotifications] check their package against these, and refuse this app's
 * whatever the profile says.
 */
internal class TaskApps(
    task: Task,
    profile: DeviceProfile,
) {
    /** The packages of all the task's roles, each with its app's other parts ([DeviceProfile.parts]). */
    val packages: List<String> = task.apps.flatMap { listOf(profile.packageOf(it)) + profile.parts[it].orEmpty() }

    /** The packages of the task's roles that the reset clears. */
    val cleared: List<String> = task.apps.filter { it in CLEARED_ROLES }.map(profile::packageOf)
}

/** Roles whose app the reset clears with `pm clear`: what they keep would outlive the task. */
internal val CLEARED_ROLES: Set<String> = setOf(CLOCK, CONTACTS)
