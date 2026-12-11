/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt, `start` / `restart` /
 * `startView` / `activitiesFor`).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: one entry point takes the intent the app built, only an
 * activity the app could start itself is started, URI-grant flags are stripped, the launch gate is
 * a pure function, and started tasks are recorded as the agent's own.
 */
package dev.phoneagent.privileged.cap

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.phoneagent.privileged.StartResult
import java.lang.reflect.Method

/**
 * Starts activities on an agent display (research §2.4 step 2).
 *
 * What the helper guarantees, whatever the app asks for: the target display is one of its own, the
 * app is the copy installed for the helper's user, an app the user has visible on the main screen
 * is never started, no start takes a task from another display ([LaunchGate.placement]: it gets
 * this display's own task, a new one, or is refused), a cold start never kills a process whose
 * tasks live elsewhere (nor anything, from a task list read at its limit), and the intent cannot
 * carry another intent ([NestedIntents]). Above all, it starts only the activity the app
 * could start with `startActivity` itself, and lends it nothing of the shell's: every path (the
 * direct start, the `am start` fallback, and the force-stop of a cold start) acts on the one
 * [LaunchTargets.Target.Allowed] that [LaunchTargets.check] returned, in the helper's user.
 * Which intents the agent may send at all is decided by the app's PolicyEngine
 * (phase1-architecture §6); the helper is not a second policy.
 */
internal class Launcher(
    platform: Platform,
    context: Context,
    app: ServedApp,
    private val displays: VirtualDisplays,
    private val tasks: TaskTable,
    private val ownership: TaskOwnership,
) {
    private val myUser = app.user
    private val commands = platform.commands
    private val starter = ActivityStarter(platform.bridge, commands)
    private val keyguard = Keyguard(platform.bridge)
    private val targets = LaunchTargets(context, app)

    /** Starts [intent] on [displayId]; see [StartResult]. */
    fun start(
        displayId: Int,
        intent: Intent?,
        userId: Int,
        cold: Boolean,
    ): Int {
        val refusal = refuse(displayId, intent, userId)
        return when {
            refusal != null -> {
                Log.w(TAG, "startActivity refused (${refusal.reason}): ${refusal.detail}")
                refusal.reason.result
            }

            keyguard.read() != LockState.Known(locked = false) -> {
                Log.w(TAG, "startActivity refused: the phone is locked, or its lock state is unknown")
                StartResult.LOCKED
            }

            else -> {
                attempt(displayId, checkNotNull(intent), cold)
            }
        }
    }

    /** Why the helper will not even look at this request, or null. */
    private fun refuse(
        displayId: Int,
        intent: Intent?,
        userId: Int,
    ): LaunchTargets.Target.Refused? {
        val nested = intent?.let(NestedIntents::find)
        return when {
            intent == null -> {
                LaunchTargets.Target.Refused(LaunchRefusal.BAD_REQUEST, "no intent")
            }

            !displays.owns(displayId) -> {
                LaunchTargets.Target.Refused(LaunchRefusal.BAD_REQUEST, "display $displayId is not one of the agent's")
            }

            userId != myUser && userId != USER_CURRENT -> {
                LaunchTargets.Target.Refused(LaunchRefusal.BAD_REQUEST, "user $userId is not the helper's user $myUser")
            }

            nested != null -> {
                LaunchTargets.Target.Refused(LaunchRefusal.NESTED_INTENT, nested)
            }

            else -> {
                null
            }
        }
    }

    private fun attempt(
        displayId: Int,
        intent: Intent,
        cold: Boolean,
    ): Int =
        try {
            launch(displayId, intent, cold)
        } catch (e: CapabilityUnavailable) {
            Log.e(TAG, "startActivity failed", e)
            StartResult.ERROR
        }

    private fun launch(
        displayId: Int,
        intent: Intent,
        cold: Boolean,
    ): Int =
        when (val target = targets.check(intent)) {
            is LaunchTargets.Target.Refused -> {
                Log.w(TAG, "not starting on display $displayId (${target.reason}): ${target.detail}")
                target.reason.result
            }

            is LaunchTargets.Target.Allowed -> {
                gated(displayId, target, cold)
            }
        }

    private fun gated(
        displayId: Int,
        target: LaunchTargets.Target.Allowed,
        cold: Boolean,
    ): Int {
        val pkg = target.activity.packageName
        val snapshot = tasks.read()
        val gate = LaunchGate.refuse(snapshot.rows, listOf(pkg), displayId, displays.ids(), myUser)
        val placement = LaunchGate.placement(snapshot, target.task, displayId, myUser)
        return when {
            gate != null -> {
                Log.i(TAG, "not starting $pkg on display $displayId: StartResult $gate")
                gate
            }

            placement == LaunchGate.Placement.REFUSE -> {
                Log.i(TAG, "not starting ${target.activity} on display $displayId: its single task may be elsewhere")
                StartResult.TASK_ELSEWHERE
            }

            else -> {
                started(displayId, target, cold, snapshot, placement)
            }
        }
    }

    private fun started(
        displayId: Int,
        target: LaunchTargets.Target.Allowed,
        cold: Boolean,
        snapshot: TaskRead,
        placement: LaunchGate.Placement,
    ): Int {
        // Decided before the force-stop: a start that cannot happen must not cost the app its process.
        val unstartable = starter.unstartable(target)
        if (unstartable != null) {
            Log.w(TAG, "not starting ${target.activity} on display $displayId: $unstartable")
            return StartResult.ERROR
        }
        return stopThenStart(displayId, target, cold, snapshot, placement)
    }

    private fun stopThenStart(
        displayId: Int,
        target: LaunchTargets.Target.Allowed,
        cold: Boolean,
        snapshot: TaskRead,
        placement: LaunchGate.Placement,
    ): Int {
        val pkg = target.activity.packageName
        val decision = if (cold) LaunchGate.coldStart(snapshot, pkg, displayId, myUser) else null
        val coldDone = decision != null && restart(decision, pkg, displayId)
        val newTask = placement == LaunchGate.Placement.NEW_TASK
        if (!starter.start(displayId, target, myUser, newTask)) return StartResult.ERROR
        ownership.remember(tasks.topTask(displayId))
        return if (cold && !coldDone) StartResult.COLD_IGNORED else StartResult.OK
    }

    /**
     * Force-stops [target] so it starts from its first screen, when [decision] says so: only when
     * every task of the app is on this display, as far as a read that was not cut shows; elsewhere
     * it is state the user or another agent task still needs. Returns whether the process was
     * actually stopped.
     */
    private fun restart(
        decision: LaunchGate.ColdStart,
        target: String,
        displayId: Int,
    ): Boolean =
        when (decision) {
            LaunchGate.ColdStart.KEEP_PROCESS -> {
                Log.i(TAG, "cold start of $target downgraded: it has tasks outside display $displayId, or may have")
                false
            }

            LaunchGate.ColdStart.RESTART -> {
                commands.run("am", "force-stop", "--user", "$myUser", target).ok
            }
        }

    private companion object {
        const val TAG = "PhoneAgentHelper"

        /** `UserHandle.USER_CURRENT`: accepted, and taken as the helper's user. */
        const val USER_CURRENT = -2
    }
}

/**
 * The two ways to put an activity on a display, in order of preference: the hidden
 * `startActivityAsUser` with `ActivityOptions.setLaunchDisplayId`, then `am start --display` with
 * the intent spelled out as arguments. Both start [LaunchTargets.Target.Allowed.intent], a copy of
 * the intent that was checked (plus [Intent.FLAG_ACTIVITY_MULTIPLE_TASK] when it is to get a new
 * task), in the helper's user; neither looks at the request again.
 */
private class ActivityStarter(
    private val bridge: SystemBridge,
    private val commands: CommandRunner,
) {
    /**
     * Why [target] cannot be started at all, known before anything is done to the app: this build
     * has no `startActivityAsUser` to look up, and `am start` cannot carry the intent. Null when a
     * path exists. A `startActivityAsUser` that is there but fails when called is only known by
     * calling it; [start] then falls back as usual. Throws [CapabilityUnavailable] when the
     * activity task manager itself cannot be reached, as [start] would.
     */
    fun unstartable(target: LaunchTargets.Target.Allowed): String? {
        val missing = directMissing(bridge.activityTaskManager) ?: return null
        return amProblem(target.intent)?.let { "$missing, and $it" }
    }

    /** Why [atm] has no `startActivityAsUser` to look up, or null when it has one. */
    private fun directMissing(atm: Any): String? =
        try {
            startMethod(atm).let { null }
        } catch (e: CapabilityUnavailable) {
            e.message
        }

    /**
     * Starts [target] on [displayId] in [userId]; false when every path failed. With [newTask] the
     * intent goes with [Intent.FLAG_ACTIVITY_MULTIPLE_TASK], so the system makes a new task for it
     * instead of reusing one.
     */
    fun start(
        displayId: Int,
        target: LaunchTargets.Target.Allowed,
        userId: Int,
        newTask: Boolean,
    ): Boolean {
        val atm = bridge.activityTaskManager
        val answer =
            try {
                startDirectly(atm, displayId, intent(target, newTask), userId)
            } catch (e: CapabilityUnavailable) {
                Log.w(TAG, "startActivityAsUser unavailable, falling back to am start", e)
                return amStart(displayId, target.activity, intent(target, newTask), userId)
            }
        // It ran: an answer that is not a start result is a failure, never a reason to start again.
        val started = answer as? Int
        if (started == null || started < 0) Log.w(TAG, "startActivityAsUser(${target.intent}) -> $answer")
        return started != null && started >= 0
    }

    /** A new copy of [target]'s intent for one start path; with [Intent.FLAG_ACTIVITY_MULTIPLE_TASK] if [newTask]. */
    private fun intent(
        target: LaunchTargets.Target.Allowed,
        newTask: Boolean,
    ): Intent = target.intent.apply { if (newTask) addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK) }

    /** [atm]'s `startActivityAsUser`; throws [CapabilityUnavailable] when it has none. */
    private fun startMethod(atm: Any): Method = bridge.method(atm, "startActivityAsUser", START_PARAMETERS)

    /** Calls `startActivityAsUser`; throws [CapabilityUnavailable] when it is missing or fails through reflection. */
    private fun startDirectly(
        atm: Any,
        displayId: Int,
        intent: Intent,
        userId: Int,
    ): Any? {
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        return reflecting("IActivityTaskManager.startActivityAsUser") {
            startMethod(
                atm,
            ).invoke(atm, null, SHELL_PACKAGE, null, intent, intent.type, null, null, 0, 0, null, options, userId)
        }
    }

    /**
     * `am start` with the whole intent: user, component, action (MAIN too: MAIN with LAUNCHER and
     * without it are different intents), data, type, categories and flags, so it starts what
     * `startActivityAsUser` would have. An intent it cannot carry ([amProblem]) is not started
     * this way (false).
     */
    private fun amStart(
        displayId: Int,
        activity: ComponentName,
        intent: Intent,
        userId: Int,
    ): Boolean {
        val problem = amProblem(intent)
        if (problem != null) {
            Log.w(TAG, "not falling back to am start for $intent: $problem")
            return false
        }
        return commands.run(amArguments(displayId, activity, intent, userId)).ok
    }

    /** What of [intent] `am start` has no faithful spelling for, or null. */
    private fun amProblem(intent: Intent): String? =
        when {
            intent.extras?.isEmpty == false -> "am start cannot carry its extras"
            intent.clipData != null -> "am start cannot carry its ClipData"
            else -> null
        }

    /** `am start` arguments for [intent], which starts [activity]. */
    private fun amArguments(
        displayId: Int,
        activity: ComponentName,
        intent: Intent,
        userId: Int,
    ): List<String> =
        buildList {
            addAll(listOf("am", "start", "--user", "$userId", "--display", "$displayId"))
            addAll(listOf("-n", activity.flattenToShortString()))
            intent.action?.let { addAll(listOf("-a", it)) }
            intent.dataString?.let { addAll(listOf("-d", it)) }
            intent.type?.let { addAll(listOf("-t", it)) }
            intent.categories?.forEach { addAll(listOf("-c", it)) }
            // Decimal: am reads the flags with Integer.decode, which takes no hex above 0x7fffffff.
            if (intent.flags != 0) addAll(listOf("-f", "${intent.flags}"))
        }

    private companion object {
        const val TAG = "PhoneAgentHelper"

        /** The package name the shell context reports; the activity manager checks it against our uid. */
        const val SHELL_PACKAGE = "com.android.shell"

        /**
         * `startActivityAsUser(caller, callingPackage, callingFeatureId, intent, resolvedType,
         * resultTo, resultWho, requestCode, flags, profilerInfo, options, userId)`.
         */
        const val START_PARAMETERS = 12
    }
}

/** What [Keyguard.read] found. `startActivity` treats anything but `Known(false)` as locked. */
internal sealed interface LockState {
    /** Read from the window manager: whether the lock screen is showing. */
    data class Known(
        val locked: Boolean,
    ) : LockState

    /** Not readable; [reason] names the entry point and the failure, as `probe()` reports it. */
    data class Unknown(
        val reason: String,
    ) : LockState
}

/**
 * Whether the phone is locked, from `IWindowManager.isKeyguardLocked()`. `startActivity` and
 * `probe()` both read it here. `KeyguardManager` is not used: it answers false when the call to
 * the window manager fails, and `isDeviceLocked` is about credentials, not the lock screen.
 */
internal class Keyguard(
    private val bridge: SystemBridge,
) {
    fun read(): LockState =
        try {
            LockState.Known(locked())
        } catch (e: CapabilityUnavailable) {
            Log.w(TAG, "cannot read the lock state", e)
            LockState.Unknown(reasonFor(e))
        }

    /** Throws [CapabilityUnavailable] when the method is missing, fails, or answers no boolean. */
    private fun locked(): Boolean {
        val wm = bridge.windowManager
        return reflecting("IWindowManager.isKeyguardLocked") {
            bridge.method(wm, "isKeyguardLocked", 0).invoke(wm) as? Boolean
                ?: throw CapabilityUnavailable("IWindowManager.isKeyguardLocked returned no boolean")
        }
    }

    private companion object {
        const val TAG = "PhoneAgentHelper"
    }
}
