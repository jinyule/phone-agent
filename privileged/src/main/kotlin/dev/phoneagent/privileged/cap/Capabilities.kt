package dev.phoneagent.privileged.cap

import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import dev.phoneagent.privileged.DisplayResult
import dev.phoneagent.privileged.GrantResult
import dev.phoneagent.privileged.MuteResult
import dev.phoneagent.privileged.PrivilegedError
import dev.phoneagent.privileged.StartResult
import dev.phoneagent.privileged.TaskOnTop
import java.io.File

/** Virtual displays the agent works on. */
internal interface DisplayCaps {
    fun createDisplay(
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
    ): Int

    fun releaseDisplay(displayId: Int)
}

/** Tasks: starting apps on a display, finding and moving them, watching the main screen. */
internal interface TaskCaps {
    fun startActivity(
        displayId: Int,
        intent: Intent?,
        userId: Int,
        cold: Boolean,
    ): Int

    fun topTask(displayId: Int): Int

    fun moveTask(
        taskId: Int,
        displayId: Int,
    ): Boolean

    fun watchMainScreen(windowMs: Int): Int

    fun mainArrivals(sinceUptimeMs: Long): Bundle

    /** The task on top of one of the agent's own displays, from one read; see `TopTaskState`. */
    fun taskOnTop(displayId: Int): TaskOnTop
}

/** Injected input, always on one of the agent's own displays. */
internal interface InputCaps {
    fun injectStroke(
        displayId: Int,
        xs: IntArray?,
        ys: IntArray?,
        times: LongArray?,
    ): Boolean

    fun injectKey(
        displayId: Int,
        keyCode: Int,
    ): Boolean
}

/** App-wide changes: muting an app, granting the app its one permission. */
internal interface SystemCaps {
    /** What the mute or unmute did, a [MuteResult]. */
    fun setAudioMuted(
        pkg: String?,
        muted: Boolean,
    ): Int

    fun grantSelf(permission: String?): Int
}

/**
 * Everything [dev.phoneagent.privileged.helper.PrivilegedCore] exposes beyond the frozen
 * handoff methods, plus the probe and the cleanup that `releaseAll` runs.
 */
internal interface Capabilities {
    val displays: DisplayCaps
    val tasks: TaskCaps
    val input: InputCaps
    val system: SystemCaps

    fun probe(): Bundle

    /**
     * Undoes everything held for the app: mutes, displays (after returning to the main screen the
     * tasks on them that were seen elsewhere), task ownership. Every kind and every
     * resource within it is released on its own: a failure is logged, the rest still go, and the
     * resource that failed is kept for the next call. Returns what was released. Never throws.
     */
    fun releaseAll(): String

    /**
     * The helper has begun to exit (the app asked it to shut down, or the lifecycle is leaving):
     * from now on nothing is taken that [releaseAll] would have to undo, so a mute is refused;
     * unmutes and [releaseAll] go on. Called before the last [releaseAll]. Returns once a mute,
     * unmute or restore under way is done. Never throws.
     */
    fun beginShutdown()
}

/** The app the helper serves: its package and uid. */
internal data class ServedApp(
    val packageName: String,
    val uid: Int,
) {
    /** The Android user the app runs as. */
    val user: Int get() = uid / PER_USER_RANGE

    /** Whether [otherUid] is this app, in any user (the same app id). */
    fun isSameApp(otherUid: Int): Boolean = otherUid % PER_USER_RANGE == uid % PER_USER_RANGE

    private companion object {
        const val PER_USER_RANGE = 100_000
    }
}

/** What the capabilities reach outside this process; a test replaces each part. */
internal class Platform(
    val bridge: SystemBridge,
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val commands: CommandRunner = ShellCommands.runner,
    /** Where state that must outlive the helper is kept; the shell user can write here. */
    val stateDir: File = File("/data/local/tmp"),
    /** `VirtualDisplay.release`; a test makes it throw the way a dead system server does. */
    val releaseDisplay: (VirtualDisplay) -> Unit = VirtualDisplay::release,
)

/**
 * The capabilities as implemented on this device. Built once at startup; everything hidden is
 * reached through [SystemBridge], and a missing entry point is reported (logcat, [probe]) rather
 * than swallowed.
 */
internal class AndroidCapabilities(
    context: Context,
    app: ServedApp,
    platform: Platform = Platform(SystemBridge(context)),
) : Capabilities {
    private val bridge = platform.bridge
    private val virtualDisplays = VirtualDisplays(bridge, platform.sdkInt, releaseDisplay = platform.releaseDisplay)
    private val origins = TaskOrigins { virtualDisplays.held }
    private val taskTable = TaskTable(bridge, platform.commands, origins::beginRead)
    private val ownership = TaskOwnership()
    private val injector = InputInjector(bridge, virtualDisplays)
    private val launcher = Launcher(platform, context, app, virtualDisplays, taskTable, ownership)
    private val watch = MainScreenWatch(bridge, taskTable)
    private val ops = SystemOps(context, app, platform.commands, platform.stateDir)
    private val prober = Prober(virtualDisplays, taskTable, injector, watch, Keyguard(bridge))

    override val displays: DisplayCaps =
        object : DisplayCaps {
            override fun createDisplay(
                surface: Surface?,
                width: Int,
                height: Int,
                dpi: Int,
            ): Int = virtualDisplays.create(surface, width, height, dpi)

            override fun releaseDisplay(displayId: Int) {
                // Only a display the helper holds, usable or waiting for cleanup, has its tasks returned:
                // the main screen and other displays are not released, so their tasks stay where they are.
                if (displayId in virtualDisplays.held) returnToMain(setOf(displayId))
                virtualDisplays.release(displayId)
            }
        }

    override val tasks: TaskCaps =
        object : TaskCaps {
            override fun startActivity(
                displayId: Int,
                intent: Intent?,
                userId: Int,
                cold: Boolean,
            ): Int = launcher.start(displayId, intent, userId, cold)

            override fun topTask(displayId: Int): Int = top(displayId)

            override fun moveTask(
                taskId: Int,
                displayId: Int,
            ): Boolean = move(taskId, displayId)

            override fun watchMainScreen(windowMs: Int): Int = watch.watch(windowMs)

            override fun mainArrivals(sinceUptimeMs: Long): Bundle = watch.arrivals(sinceUptimeMs)

            override fun taskOnTop(displayId: Int): TaskOnTop = onTop(displayId)
        }

    override val input: InputCaps =
        object : InputCaps {
            override fun injectStroke(
                displayId: Int,
                xs: IntArray?,
                ys: IntArray?,
                times: LongArray?,
            ): Boolean = injector.stroke(displayId, xs, ys, times)

            override fun injectKey(
                displayId: Int,
                keyCode: Int,
            ): Boolean = injector.key(displayId, keyCode)
        }

    override val system: SystemCaps =
        object : SystemCaps {
            override fun setAudioMuted(
                pkg: String?,
                muted: Boolean,
            ): Int = ops.setAudioMuted(pkg, muted).result

            override fun grantSelf(permission: String?): Int = ops.grantSelf(permission)
        }

    override fun probe(): Bundle = prober.probe()

    /** The main screen and the agent's own displays are the only ones a task may be on. */
    private fun top(displayId: Int): Int =
        if (!virtualDisplays.owns(displayId) && displayId != TaskRow.MAIN_DISPLAY) {
            Log.w(TAG, "topTask refused: display $displayId is neither ours nor the main screen")
            -1
        } else {
            try {
                taskTable.topTask(displayId)
            } catch (e: CapabilityUnavailable) {
                Log.e(TAG, "topTask failed", e)
                -1
            }
        }

    /**
     * Only the agent's own displays, stricter than [top]: the hand-out it serves moves the app on
     * top of one, so the main screen and other displays are refused, as UNKNOWN.
     */
    private fun onTop(displayId: Int): TaskOnTop =
        if (!virtualDisplays.owns(displayId)) {
            Log.w(TAG, "taskOnTop refused: display $displayId is not ours")
            TopTasks.unknown()
        } else {
            try {
                TopTasks.of(taskTable.on(displayId))
            } catch (unavailable: CapabilityUnavailable) {
                // No usable task list (the hidden API cannot be read): which task is on top is not
                // known, so the only answer is that.
                Log.e(TAG, "taskOnTop: no usable task list", unavailable)
                TopTasks.unknown()
            }
        }

    private fun move(
        taskId: Int,
        displayId: Int,
    ): Boolean {
        val heldBeforeTheRead = virtualDisplays.held
        val rows =
            try {
                taskTable.rows()
            } catch (e: CapabilityUnavailable) {
                Log.e(TAG, "moveTask failed", e)
                null
            }
        // As they were at the read, taken before and after it: a display the agent held at either
        // time still counts as the agent's, also one released while the list was taken or during the move.
        val agentDisplays = heldBeforeTheRead + virtualDisplays.held
        val refusal =
            if (rows == null) {
                "the task list is unreadable"
            } else {
                ownership.refuse(taskId, displayId, rows, virtualDisplays.ids(), watch.spilled())
            }
        return if (refusal != null) {
            Log.w(TAG, "moveTask refused: $refusal")
            false
        } else {
            // A task handed to the user stays ours, so it can be taken back.
            ownership.remember(taskId)
            val fromOutside = rows?.firstOrNull { it.taskId == taskId }?.displayId !in agentDisplays
            taskTable.moveToDisplay(taskId, displayId).also { moved ->
                // Brought onto an agent display from off them by the helper: the agent's, not the user's.
                if (moved && displayId != TaskRow.MAIN_DISPLAY && fromOutside) origins.forget(taskId)
            }
        }
    }

    /**
     * Moves the tasks of [displayIds] that a read saw on another display back to the main screen
     * ([TaskOrigins]), from one read of the list made while the displays are still held. Nothing
     * here stops the release that follows: a list it cannot read (null), or a task it cannot move,
     * is logged and left to go with its display. No displays, nothing to return: the list is not read.
     */
    private fun returnToMain(displayIds: Set<Int>): Returned? =
        if (displayIds.isEmpty()) Returned(0, 0) else readAndReturn(displayIds)

    /** [returnToMain] for one display or more. */
    private fun readAndReturn(displayIds: Set<Int>): Returned? {
        val read = readOrNull()
        if (read == null) {
            Log.e(TAG, "tasks of display ${displayIds.joinToString()} not returned")
            return null
        }
        val returned =
            returnTasks(
                read.rows,
                displayIds,
                origins,
                { taskTable.returnToMain(it, read.tokens[it]) },
            ) { message, e ->
                Log.w(TAG, message, e)
            }
        if (returned.moved + returned.failed > 0) Log.i(TAG, "tasks returned to the main screen: $returned")
        return returned
    }

    /** One read of the task list, or null when it cannot be read. */
    @Suppress("TooGenericExceptionCaught") // A list torn while it is read throws whatever the list throws.
    private fun readOrNull(): TaskRead? =
        try {
            taskTable.read()
        } catch (e: CapabilityUnavailable) {
            Log.e(TAG, "the task list is unreadable", e)
            null
        } catch (e: RuntimeException) {
            Log.e(TAG, "the task list is unreadable", e)
            null
        }

    override fun releaseAll(): String =
        releaseSteps(
            "mutes restored" to ops::unmuteAll,
            "tasks returned to the main screen" to {
                returnToMain(virtualDisplays.held) ?: "none, the task list is unreadable"
            },
            "displays released" to virtualDisplays::releaseAll,
            "tasks forgotten" to {
                // A display whose release failed waits for the next releaseAll, which still returns its tasks.
                if (virtualDisplays.held.isEmpty()) origins.clear()
                // Cleared even then: ownership only decides whether moveTask refuses, and what goes back
                // is decided by origins alone. Kept, it would let the next session move a task handed
                // to the user off the main screen.
                ownership.clear()
            },
        )

    override fun beginShutdown() {
        ops.refuseMutes()
    }

    companion object {
        private const val TAG = "PhoneAgentHelper"

        /**
         * Wires the capabilities for [appPackage] (uid [appUid]) and restores mutes an earlier
         * helper may have left behind.
         */
        fun create(
            context: Context,
            appPackage: String,
            appUid: Int,
        ): AndroidCapabilities = create(context, ServedApp(appPackage, appUid), Platform(SystemBridge(context)))

        /** [create] on [platform]. */
        fun create(
            context: Context,
            app: ServedApp,
            platform: Platform,
        ): AndroidCapabilities = AndroidCapabilities(context, app, platform).apply { ops.recoverMutes() }
    }
}

/**
 * The capabilities of a helper that could not reach the framework: every call reports
 * "not implemented" with the reason, so the app learns why instead of seeing a silent failure.
 */
internal class NoCapabilities(
    private val reason: String,
) : Capabilities {
    override val displays: DisplayCaps =
        object : DisplayCaps {
            override fun createDisplay(
                surface: Surface?,
                width: Int,
                height: Int,
                dpi: Int,
            ): Int {
                Log.w(TAG, "createDisplay unavailable: $reason")
                return DisplayResult.FAILED
            }

            override fun releaseDisplay(displayId: Int) = Unit
        }

    override val tasks: TaskCaps =
        object : TaskCaps {
            override fun startActivity(
                displayId: Int,
                intent: Intent?,
                userId: Int,
                cold: Boolean,
            ): Int = StartResult.ERROR

            override fun topTask(displayId: Int): Int = -1

            override fun moveTask(
                taskId: Int,
                displayId: Int,
            ): Boolean = false

            override fun watchMainScreen(windowMs: Int): Int = -1

            override fun mainArrivals(sinceUptimeMs: Long): Bundle =
                throw PrivilegedError.notImplemented("mainArrivals ($reason)")

            override fun taskOnTop(displayId: Int): TaskOnTop = TopTasks.unknown()
        }

    override val input: InputCaps =
        object : InputCaps {
            override fun injectStroke(
                displayId: Int,
                xs: IntArray?,
                ys: IntArray?,
                times: LongArray?,
            ): Boolean = false

            override fun injectKey(
                displayId: Int,
                keyCode: Int,
            ): Boolean = false
        }

    override val system: SystemCaps =
        object : SystemCaps {
            override fun setAudioMuted(
                pkg: String?,
                muted: Boolean,
            ): Int = MuteResult.NOT_DONE

            override fun grantSelf(permission: String?): Int = GrantResult.FAILED
        }

    override fun probe(): Bundle = throw PrivilegedError.notImplemented("probe ($reason)")

    override fun releaseAll(): String = "nothing (capabilities unavailable: $reason)"

    /** Nothing can be muted here, so there is nothing to refuse. */
    override fun beginShutdown(): Unit = Unit

    private companion object {
        const val TAG = "PhoneAgentHelper"
    }
}
