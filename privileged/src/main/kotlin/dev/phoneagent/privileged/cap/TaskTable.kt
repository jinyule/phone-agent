/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt, `tasksOn` / `allTasks` /
 * `packagesOf` / `taskRows` / `moveTask`).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: one reader produces the shared TaskRow snapshot (including
 * visibility and activity type), and missing fields are reported instead of silently defaulted.
 */
package dev.phoneagent.privileged.cap

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.util.Log
import java.lang.reflect.Field

/**
 * Reads the task list and moves tasks between displays through `IActivityTaskManager`
 * (`REAL_GET_TASKS`, which the shell user holds, makes every app's tasks visible).
 */
internal class TaskTable(
    private val bridge: SystemBridge,
    private val commands: CommandRunner = ShellCommands.runner,
    /**
     * Called as each read begins, before the list is taken; what it returns gets the rows of that
     * read if it did not fail, as [read] returns them, before its caller does.
     */
    private val beginRead: () -> (List<TaskRow>) -> Unit = { {} },
) {
    private val fields by lazy { TaskFields(bridge.taskInfo) }

    /**
     * Every task on every display, at most [MAX_TASKS], in the order the system returns them
     * (`RunningTasks.getTasks`): each display's focused visible task first, then the other visible
     * ones, then the rest by display, and the list cut after that many; that is the order from
     * Android 14, where agent displays start (before, by last active time). The system orders by
     * requested visibility (`Task.isVisibleRequested` from Android 15), which a row reports as
     * [TaskRow.visibleRequested], while [TaskRow.visible] is `TaskInfo.isVisible`, the actual one;
     * the two differ only during a transition. Throws [CapabilityUnavailable] when the task list
     * cannot be read: callers must refuse to act rather than guess.
     */
    fun rows(): List<TaskRow> = read().rows

    /** The tasks on [displayId], top first, from one read of the list ([rows]), cut if that read was. */
    fun on(displayId: Int): TaskRead {
        val read = read()
        return TaskRead(read.rows.filter { it.displayId == displayId }, read.cut)
    }

    /** Every task on every display ([rows]) from one read, and whether that read was cut. */
    fun read(): TaskRead {
        val onRead = beginRead()
        val atm = bridge.activityTaskManager
        val withDisplay = atm.javaClass.methods.firstOrNull { it.name == "getTasks" && it.parameterTypes.size == 4 }
        val tasks =
            reflecting("IActivityTaskManager.getTasks") {
                if (withDisplay != null) {
                    withDisplay.invoke(atm, MAX_TASKS, false, false, INVALID_DISPLAY)
                } else {
                    bridge.method(atm, "getTasks", 3).invoke(atm, MAX_TASKS, false, false)
                }
            } as? List<*> ?: throw CapabilityUnavailable("getTasks returned no list")
        val infos = tasks.filterNotNull()
        val rows = reflecting("TaskInfo fields") { infos.mapIndexed(fields::read) }
        val tokens = reflecting("TaskInfo.token") { infos.associate(fields::token) }
        onRead(rows)
        return TaskRead(rows, cut = tasks.size >= MAX_TASKS, tokens = tokens)
    }

    /** The task on top of [displayId], or -1. */
    fun topTask(displayId: Int): Int = rows().firstOrNull { it.displayId == displayId }?.taskId ?: -1

    /**
     * `IActivityTaskManager.moveRootTaskToDisplay`, the call behind `am display move-stack`.
     * Falls back to that command when the hidden method is gone.
     */
    fun moveToDisplay(
        taskId: Int,
        displayId: Int,
    ): Boolean {
        val atm = bridge.activityTaskManager
        return try {
            reflecting("IActivityTaskManager.moveRootTaskToDisplay") {
                bridge.method(atm, "moveRootTaskToDisplay", 2).invoke(atm, taskId, displayId)
            }
            true
        } catch (e: CapabilityUnavailable) {
            Log.w(TAG, "moveRootTaskToDisplay unavailable, falling back to am", e)
            commands.run("am", "display", "move-stack", "$taskId", "$displayId").ok
        }
    }

    /**
     * Returns [taskId] to the main screen ([moveToDisplay]), which puts it on top there, over the
     * page the user is on; then puts it at the bottom with [token] (`TaskInfo.token`, the same
     * before and after the move): `IWindowOrganizerController.applyTransaction` with a
     * `WindowContainerTransaction` that reorders it to the bottom, which the shell user may apply
     * (`MANAGE_ACTIVITY_TASKS`). For that moment the task is resumed on top: the app the user is on
     * pauses and stops, then restarts and resumes, and the returned activity is recreated once by
     * the display change, as on any configuration change. A task that cannot be put at the bottom
     * (no token, no organizer controller, a refused transaction) is logged and left on top; it is
     * back on the main screen all the same. Returns whether the move went through.
     */
    fun returnToMain(
        taskId: Int,
        token: Any?,
    ): Boolean {
        val moved = moveToDisplay(taskId, TaskRow.MAIN_DISPLAY)
        if (moved) {
            try {
                toBottom(token ?: throw CapabilityUnavailable("the system reported no window container token"))
            } catch (e: CapabilityUnavailable) {
                Log.w(TAG, "task $taskId is back on the main screen, on top: it cannot be put at the bottom", e)
            }
        }
        return moved
    }

    // WindowContainerTransaction has no public equivalent; without it the task stays on top.
    @SuppressLint("PrivateApi")
    private fun toBottom(token: Any) {
        val atm = bridge.activityTaskManager
        reflecting("IWindowOrganizerController.applyTransaction") {
            val organizer =
                bridge.method(atm, "getWindowOrganizerController", 0).invoke(atm)
                    ?: throw CapabilityUnavailable("no window organizer controller")
            val transactionType = Class.forName("android.window.WindowContainerTransaction")
            val transaction = transactionType.getConstructor().newInstance()
            transactionType
                .getMethod(
                    "reorder",
                    Class.forName("android.window.WindowContainerToken"),
                    Boolean::class.javaPrimitiveType,
                ).invoke(transaction, token, false)
            bridge.method(organizer, "applyTransaction", 1).invoke(organizer, transaction)
        }
    }

    private companion object {
        const val TAG = "PhoneAgentHelper"

        /** `Display.INVALID_DISPLAY`: getTasks does not filter by display. */
        const val INVALID_DISPLAY = -1
    }
}

/** How many tasks one read of the list asks for; the system leaves out the ones after that. */
internal const val MAX_TASKS = 100

/**
 * [rows] from one read of the task list, in the system's order, and whether the read was [cut]:
 * it returned [MAX_TASKS] rows, so there may be more tasks, which the system left out (a system
 * with exactly that many is cut too). A cut is seen only because the system returns exactly as
 * many as asked for when it has more; a system that cut its list shorter on its own would look
 * complete.
 */
internal class TaskRead(
    val rows: List<TaskRow>,
    val cut: Boolean,
    /** `TaskInfo.token` of each task id from the same read, null when not reported: the system's handle on the task. */
    val tokens: Map<Int, Any?> = emptyMap(),
)

/** The `TaskInfo` fields a [TaskRow] is built from; optional ones are missing on some builds. */
private class TaskFields(
    taskInfo: Class<*>,
) {
    private val taskId = taskInfo.getField("taskId")
    private val displayId = taskInfo.getField("displayId")
    private val topActivity = taskInfo.getField("topActivity")
    private val baseActivity = taskInfo.getField("baseActivity")
    private val userId = optional(taskInfo, "userId")
    private val isVisible = optional(taskInfo, "isVisible")
    private val isVisibleRequested = optional(taskInfo, "isVisibleRequested")
    private val topActivityType = optional(taskInfo, "topActivityType")
    private val realActivity = optional(taskInfo, "realActivity")
    private val baseIntent = optional(taskInfo, "baseIntent")
    private val token = optional(taskInfo, "token")

    /** The task's id and its `TaskInfo.token`, null when the system does not report one. */
    fun token(task: Any): Pair<Int, Any?> = taskId.getInt(task) to token?.get(task)

    /** [index] is the position in the order the system returned, used when visibility is missing. */
    fun read(
        index: Int,
        task: Any,
    ): TaskRow {
        val top = topActivity.get(task) as? ComponentName
        val base = baseActivity.get(task) as? ComponentName
        return TaskRow(
            taskId = taskId.getInt(task),
            displayId = displayId.getInt(task),
            packages = listOfNotNull(top?.packageName, base?.packageName).distinct(),
            topActivity = top?.className,
            userId = userId?.getInt(task) ?: TaskRow.UNKNOWN_USER,
            // Without the field, only the first task the system returned counts as visible (as in Mika).
            visible = isVisible?.getBoolean(task) ?: (index == 0),
            visibleRequested = isVisibleRequested?.getBoolean(task) ?: false,
            standard = topActivityType?.getInt(task)?.let { it in STANDARD_TYPES } ?: true,
            basePackage = base?.packageName,
            realActivity = (realActivity?.get(task) as? ComponentName)?.flattenToString(),
            document = (baseIntent?.get(task) as? Intent)?.let { it.flags and Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0 },
        )
    }

    private companion object {
        /** `WindowConfiguration.ACTIVITY_TYPE_UNDEFINED` and `_STANDARD`. */
        val STANDARD_TYPES = setOf(0, 1)

        fun optional(
            owner: Class<*>,
            name: String,
        ): Field? =
            try {
                owner.getField(name)
            } catch (e: NoSuchFieldException) {
                android.util.Log.i("PhoneAgentHelper", "TaskInfo.$name is missing on this build", e)
                null
            }
    }
}
