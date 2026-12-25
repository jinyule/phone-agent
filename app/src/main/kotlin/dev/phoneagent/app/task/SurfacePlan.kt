package dev.phoneagent.app.task

import android.content.Context
import android.view.Display
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.AndroidScreenSystem
import dev.phoneagent.app.adapters.screen.FramedHost
import dev.phoneagent.app.adapters.screen.HelperInput
import dev.phoneagent.app.adapters.screen.HelperScreenSystem
import dev.phoneagent.app.adapters.screen.ScreenTimings
import dev.phoneagent.app.adapters.surface.HeldDisplay
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SpillWatch
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext

/** Where a task runs (phase1 §2.2), chosen once as it starts, before its session exists. */
internal sealed interface SurfacePlan {
    /**
     * Gives back what the task holds, also when the caller is cancelled. A display in a handoff
     * move is closed to new calls now and physically released after the move returns.
     */
    suspend fun release()

    /**
     * Sends once the task's agent display is lost, gone with its helper; to a collector that comes
     * later, at once while the display is gone. Never for a task on the main display.
     */
    val lost: Flow<Unit>

    /**
     * On [task]'s own agent display [held], which [surfaces] made for it and keeps until [release];
     * the helper's calls run on [io].
     */
    class Agent(
        val task: TaskId,
        val surfaces: HelperSurfaces,
        val held: HeldDisplay,
        private val io: CoroutineDispatcher = Dispatchers.IO,
    ) : SurfacePlan {
        override suspend fun release() {
            withContext(NonCancellable + io) { surfaces.release(task, held) }
        }

        // A collector that comes as the display goes may see it gone and hear the loss too: once.
        override val lost: Flow<Unit> =
            surfaces.lost
                .onSubscription { if (surfaces.displayOf(task) == null) emit(task) }
                .filter { it == task }
                .map { }
                .take(1)
    }

    /**
     * On the main display, in front of the user. [reason] is why the task has no agent display;
     * `null` when it was not asked for one.
     */
    data class Main(
        val reason: SurfaceUnavailableReason?,
    ) : SurfacePlan {
        override suspend fun release() = Unit

        override val lost: Flow<Unit> get() = emptyFlow()
    }
}

/** Chooses where a new task runs. */
internal fun interface SurfacePlanner {
    /** Where [task] runs; the caller gives back what the plan holds ([SurfacePlan.release]). */
    suspend fun plan(task: TaskId): SurfacePlan
}

/**
 * Runs a task on an agent display from [surfaces] when it gives one, else on the main display for
 * the reason it gives. A display given whose helper went before [displayOf] found it is given back,
 * and the task runs on the main display as the helper is not ready. A task the user wants in front
 * of them ([onMain], read first) runs on the main display, with no reason, and asks for no agent
 * display. The helper's calls and [onMain] run on [io].
 *
 * A display given is the planner's until an agent plan holding it has reached the caller: one
 * [displayOf] did not find, one given as [displayOf] throws, and one whose plan a caller cancelled
 * meanwhile never gets (`withContext` drops it) are given back, on [io] and not cancellable,
 * before the plan or the failure goes on.
 */
internal class DisplayPlanner(
    private val surfaces: HelperSurfaces,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val displayOf: (TaskId) -> HeldDisplay? = surfaces::displayOf,
    private val onMain: () -> Boolean = { false },
) : SurfacePlanner {
    override suspend fun plan(task: TaskId): SurfacePlan {
        // Set on io once the display is given; cleared once an agent plan holding it came back.
        var holding = false
        try {
            return withContext(io) { planned(task) { holding = true } }
                .also { if (it is SurfacePlan.Agent) holding = false }
        } finally {
            if (holding) withContext(NonCancellable + io) { surfaces.release(task) }
        }
    }

    /** [task]'s plan; [given] is called once [surfaces] gave it a display ([plan] gives it back unless held). */
    private suspend fun planned(
        task: TaskId,
        given: () -> Unit,
    ): SurfacePlan {
        if (onMain()) return SurfacePlan.Main(reason = null)
        return when (val allocation = surfaces.agentDisplay(task)) {
            is SurfaceAllocation.Unavailable -> {
                SurfacePlan.Main(allocation.reason)
            }

            is SurfaceAllocation.Ready -> {
                given()
                val held = displayOf(task)
                if (held != null) {
                    SurfacePlan.Agent(task, surfaces, held, io)
                } else {
                    SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)
                }
            }
        }
    }
}

/**
 * [plan]'s screen port for [task], read with [analyzer]: the main display's, or the agent
 * display's (its frames, the helper's input, the packages it starts muted) behind a [SpillWatch].
 * It judges swipes by [tuning], which must be the one the task's policy has
 * ([AndroidScreen.Options.tuning]).
 *
 * An agent display's port must fit the limits of the task's [loop]; the main display's reads none
 * of them. Throws [IllegalArgumentException] when it does not ([agentTimings]).
 */
@Suppress("LongParameterList") // The task, where it runs, and the parts its assembly gives the port.
internal fun screenPort(
    context: Context,
    plan: SurfacePlan,
    task: TaskId,
    analyzer: SnapshotAnalyzer,
    tuning: PolicyTuning,
    loop: LoopConfig = LoopConfig(),
): ScreenPort {
    val system = AndroidScreenSystem(context)
    if (plan !is SurfacePlan.Agent) {
        return AndroidScreen(
            surface = SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN),
            connection = { AgentAccessibility.host.value },
            system = system,
            analyzer = analyzer,
            options = AndroidScreen.Options(tuning = tuning),
        )
    }
    val held = plan.held
    val timings = agentTimings(plan.surfaces.config, loop)
    val port =
        AndroidScreen(
            surface = held.ref,
            connection = { AgentAccessibility.host.value?.let { FramedHost(it, held.displayId, held.frames) } },
            system = HelperScreenSystem(system, held.helper) { plan.surfaces.started(task, it) },
            analyzer = analyzer,
            options = AndroidScreen.Options(timings = timings, injector = HelperInput(held.helper), tuning = tuning),
        )
    val options = SpillWatch.Options(config = plan.surfaces.config, timings = timings)
    return SpillWatch(port, held, { AgentAccessibility.host.value }, system, options)
}

/**
 * How the port of a display of [surfaces] waits in a task whose loop has the limits [loop]. Throws
 * [IllegalArgumentException] when the two do not fit: the display's wait for an app the user gives
 * back must end before the loop gives the take-back up ([LoopConfig.takeBackTimeoutMs]), which
 * would leave a move that was going to settle as failed; and the port's wait for a window must
 * leave time for the read within the loop's own look ([ScreenTimings.readDeadlineMs]).
 */
private fun agentTimings(
    surfaces: SurfaceConfig,
    loop: LoopConfig,
): ScreenTimings {
    require(surfaces.takeBackWaitMs < loop.takeBackTimeoutMs) {
        "the display's takeBackWaitMs (${surfaces.takeBackWaitMs}) must be shorter than the loop's " +
            "takeBackTimeoutMs (${loop.takeBackTimeoutMs})"
    }
    return ScreenTimings(readDeadlineMs = loop.recheckScreenTimeoutMs)
}
