/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt, the `start` /
 * `restart` / `inUseOnMainScreen` checks).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: the decisions are pure functions over a task snapshot,
 * and moving a task is gated on the agent having owned it.
 */
package dev.phoneagent.privileged.cap

import dev.phoneagent.privileged.StartResult

/** One task as the system reports it; [packages] holds the base and top activity packages. */
internal data class TaskRow(
    val taskId: Int,
    val displayId: Int,
    val packages: List<String>,
    val topActivity: String? = null,
    val userId: Int = UNKNOWN_USER,
    /** `TaskInfo.isVisible`: a window of the task is shown now. */
    val visible: Boolean = false,
    /**
     * `TaskInfo.isVisibleRequested`: the system has asked for the task to be shown. While a
     * transition is under way the two differ: a task the user is opening is requested visible
     * before its window is drawn and [visible], and one they are leaving is still [visible] after
     * it is no longer requested. False when the system does not report it.
     */
    val visibleRequested: Boolean = false,
    /** An ordinary app activity, not the launcher, recents or an assistant. */
    val standard: Boolean = true,
    /** Package of the task's base activity, the one it was started with; `null` when unknown. */
    val basePackage: String? = null,
    /**
     * The activity the task was started with (`TaskInfo.realActivity`, an alias resolved to the
     * activity it names), flattened as [android.content.ComponentName.flattenToString]: what the
     * system compares a start against when it looks for a task to reuse. `null` when unknown.
     */
    val realActivity: String? = null,
    /**
     * Whether the task was started as a document: its base intent (`TaskInfo.baseIntent`) asked for
     * [android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT]. `null` when the system does not report it.
     */
    val document: Boolean? = null,
) {
    companion object {
        const val UNKNOWN_USER = -1
        const val MAIN_DISPLAY = 0
    }
}

/**
 * Who may be started where (phase1-architecture §2.2, research §2.4 step 8: never take an app the
 * user is working with). Pure functions over a task snapshot so every branch is unit-tested.
 */
internal object LaunchGate {
    /**
     * Why [targets] must not be started on [agentDisplay], or null when it may be.
     * [agentDisplays] are all displays the helper owns; [userId] scopes the check to one copy of
     * the app (a clone in another user does not block the original). A task whose user is unknown
     * counts as a match: better to refuse than to disturb the user. A task on the main screen is in
     * use when it is shown or requested to be ([TaskRow.visible] or [TaskRow.visibleRequested]), so
     * an app the user is opening counts before its window is drawn and one they are leaving until
     * its window is gone.
     */
    fun refuse(
        tasks: List<TaskRow>,
        targets: Collection<String>,
        agentDisplay: Int,
        agentDisplays: Set<Int>,
        userId: Int,
    ): Int? {
        val mine = tasks.filter { task -> targets.any { it in task.packages } && sameUser(task, userId) }
        val onMain = mine.filter { it.displayId == TaskRow.MAIN_DISPLAY }
        val others = agentDisplays - agentDisplay
        return when {
            onMain.any { it.visible || it.visibleRequested } -> StartResult.IN_USE_ON_MAIN
            mine.any { it.displayId in others } -> StartResult.IN_USE_BY_AGENT
            else -> null
        }
    }

    /**
     * How a start of [target] on [agentDisplay] goes, from the same [read] as [refuse] and
     * [coldStart], so that the system never takes a task from another display for it (phase1
     * §3.5). Looking for a task to reuse, the system takes this display's task started with the
     * same activity first, and only then such a task on another display, which it moves here; an
     * activity that always reuses one ([TaskTarget.Kind.REUSES]) is not stopped by
     * [android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK]. A task elsewhere counts when a row
     * there is of the app ([ofApp]), or when the read was cut.
     *
     * This display's task is the target's own only when it was started with the activity and not
     * as a document ([TaskRow.document] false): the system skips a document task whose data the
     * start does not have, and the task list does not show the data. It also skips a task whose
     * top activity is finishing and one with a voice session; the task list does not show these
     * either, so for that moment a task elsewhere may still be taken. They last only while this
     * display's task is closing or busy with a voice session. It skips a task of another activity
     * type too: the list does show the top activity's type ([TaskRow.standard]), but the placement
     * does not check it, as the task of an ordinary app on the agent display is of the standard type.
     */
    fun placement(
        read: TaskRead,
        target: TaskTarget,
        agentDisplay: Int,
        userId: Int,
    ): Placement {
        val mine = read.rows.filter { sameUser(it, userId) }
        val own =
            mine.any { it.displayId == agentDisplay && it.realActivity == target.activity && it.document == false }
        val elsewhere =
            read.cut ||
                mine.any { task -> task.displayId != agentDisplay && ofApp(task, target.packageName) }
        val taken = !own && elsewhere
        return when (target.kind) {
            TaskTarget.Kind.DOCUMENT -> Placement.NEW_TASK
            TaskTarget.Kind.STANDARD -> if (taken) Placement.NEW_TASK else Placement.AS_IS
            TaskTarget.Kind.REUSES -> if (taken) Placement.REFUSE else Placement.AS_IS
        }
    }

    /**
     * What a cold start should really do for [target] on [agentDisplay], from one [read] of the task
     * list. A task elsewhere counts as for [placement]: a row of the app ([ofApp]) on another
     * display, or a cut read.
     */
    fun coldStart(
        read: TaskRead,
        target: String,
        agentDisplay: Int,
        userId: Int,
    ): ColdStart {
        val elsewhere =
            read.rows.any { task ->
                ofApp(task, target) && sameUser(task, userId) && task.displayId != agentDisplay
            }
        // Killing the process would throw away state the user or another task still has on screen;
        // from a cut read a task of the app may be among those the system left out, anywhere.
        return if (read.cut || elsewhere) ColdStart.KEEP_PROCESS else ColdStart.RESTART
    }

    /**
     * Whether [task] is one of [pkg]'s, as far as the list shows: [pkg] is at its base or top, or
     * it was started with one of [pkg]'s activities ([TaskRow.realActivity]) though other apps'
     * pages are at both ends now. A page of [pkg] only in the middle of another app's task is not
     * seen.
     */
    private fun ofApp(
        task: TaskRow,
        pkg: String,
    ): Boolean = pkg in task.packages || task.realActivity?.substringBefore('/') == pkg

    /** Whether [task] belongs to the copy of the app installed for [userId]. */
    private fun sameUser(
        task: TaskRow,
        userId: Int,
    ): Boolean = task.userId == TaskRow.UNKNOWN_USER || task.userId == userId

    /** Outcome of [coldStart]. */
    enum class ColdStart {
        /** Force-stop the app, then start it: all of its tasks are on this agent display. */
        RESTART,

        /**
         * Start it without the force-stop and report [StartResult.COLD_IGNORED]: it has tasks
         * elsewhere, or the read was cut, so it may have.
         */
        KEEP_PROCESS,
    }

    /** Outcome of [placement]. */
    enum class Placement {
        /** Start the intent as it is: the system reuses this display's own task, or makes a new one. */
        AS_IS,

        /** Add [android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK]: the system makes a new task. */
        NEW_TASK,

        /** Start nothing and answer [StartResult.TASK_ELSEWHERE]. */
        REFUSE,
    }
}

/**
 * The activity a start resolved to, as [LaunchGate.placement] needs it: its [packageName], the
 * [activity] a task started with it records (an alias resolved to the activity it names,
 * flattened as [TaskRow.realActivity] is), and how the system picks its task ([kind]).
 */
internal data class TaskTarget(
    val packageName: String,
    val activity: String,
    val kind: Kind,
) {
    /** How the system looks for a task to put the activity in, from its manifest and the intent. */
    enum class Kind {
        /** It reuses a task started with the same activity, unless asked for another task. */
        STANDARD,

        /**
         * A document (`documentLaunchMode` intoExisting or always, or the intent asks for one): a
         * task is reused only for the same data, which the task list does not show, so it always
         * gets a new task.
         */
        DOCUMENT,

        /**
         * Counted by the helper as always reusing a task, whatever the intent's flags say.
         * `launchMode` singleTask or singleInstance: the system reuses a task
         * (`ActivityStarter.resolveReusableTask`) and clears the pages above the activity in it.
         * `documentLaunchMode` never: the system drops [android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK]
         * (`adjustLaunchFlagsToDocumentMode`), so it reuses one too, except with `launchMode`
         * singleInstancePerTask, which keeps that flag; the helper counts those here as well, and
         * refuses rather than starts them.
         */
        REUSES,
    }
}

/**
 * Which tasks the helper may move where. The helper only moves tasks it started on one of its own
 * displays, so a task the user opened can never be pulled into the background, and a handed-over
 * task can be taken back from the main screen.
 */
internal class TaskOwnership {
    private val lock = Any()
    private val owned = mutableSetOf<Int>()

    /** Records [taskId] as started by the agent. */
    fun remember(taskId: Int) {
        if (taskId >= 0) synchronized(lock) { owned += taskId }
    }

    /** Forgets every task and returns how many there were; used by `releaseAll`. */
    fun clear(): Int = synchronized(lock) { owned.size.also { owned.clear() } }

    fun owns(taskId: Int): Boolean = synchronized(lock) { taskId in owned }

    /**
     * Why task [taskId] must not move to [displayId], or null when it may.
     *
     * [tasks] is the current snapshot and [agentDisplays] are the helper's own displays. [spilled]
     * are tasks that surfaced on the main screen while the agent was watching it (research §2.4
     * step 6): an app the agent drives can open another app from the background, and the system
     * puts that new task on the user's screen. Such a task may be moved back even though the agent
     * did not start it, which is what makes spill-back possible.
     */
    fun refuse(
        taskId: Int,
        displayId: Int,
        tasks: List<TaskRow>,
        agentDisplays: Set<Int>,
        spilled: Set<Int> = emptySet(),
    ): String? {
        val task = tasks.firstOrNull { it.taskId == taskId }
        val agents = task != null && task.displayId in agentDisplays
        return when {
            task == null -> {
                "task $taskId does not exist"
            }

            displayId != TaskRow.MAIN_DISPLAY && displayId !in agentDisplays -> {
                "display $displayId is neither the main screen nor one of the agent's displays"
            }

            !agents && !owns(taskId) && taskId !in spilled -> {
                "task $taskId was neither started by the agent nor seen arriving on the main screen"
            }

            else -> {
                null
            }
        }
    }
}
