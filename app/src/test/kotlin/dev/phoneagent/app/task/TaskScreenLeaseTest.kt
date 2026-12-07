@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.LoopTexts
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A screen call of a run given up at its stop deadline keeps the display: under core's real runtime
 * and the app's [LeasedScreen], the next run of the task (same port) and a new task (a port of its
 * own on the same display) are refused while it is under way, with the reason withheld from the
 * model, and go on; the display never has two calls in it.
 */
@RunWith(AndroidJUnit4::class)
class TaskScreenLeaseTest {
    private val storage = InMemoryStoragePort()
    private val leases = SurfaceLeases()
    private val gate = CompletableDeferred<Unit>()
    private var entered = 0
    private var active = 0
    private var highest = 0

    /** What the tool heard when the port refused it. */
    private val refusals = mutableListOf<String>()

    private val tool =
        FakeTool("wait_change", RiskClass.READ, timeoutMs = 3_600_000) { _, ctx ->
            try {
                checkNotNull(ctx.screen).awaitChange(1_000)
                ToolResult.ok("changed")
            } catch (refused: ScreenUnavailableException) {
                refusals += refused.message.orEmpty()
                ToolResult.failure(ToolStatus.ERROR, "unavailable")
            }
        }

    private val model =
        FakeChatModel()
            .calls(FakeChatModel.call("c1", "wait_change"))
            .calls(FakeChatModel.call("c2", "wait_change"))
            .answers("done")

    /** A port on the main display; the first call into any port here hangs, ignoring stops, until [gate]. */
    private fun port(): ScreenPort =
        object : ScreenPort {
            override val surface = SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN)

            override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot = error("not used")

            override suspend fun act(
                action: UiAction,
                on: SnapshotId?,
                judged: SnapshotId?,
                check: ActionCheck,
            ): ActionOutcome = error("not used")

            override suspend fun launch(target: LaunchTarget): ActionOutcome = error("not used")

            override suspend fun frame(
                maxEdge: Int,
                som: Boolean,
            ): Frame? = error("not used")

            override suspend fun awaitChange(timeoutMs: Long): Boolean {
                entered++
                active++
                highest = maxOf(highest, active)
                try {
                    if (entered == 1) withContext(NonCancellable) { gate.await() }
                    return true
                } finally {
                    active--
                }
            }
        }

    /** A controller whose task opened nth logs into its own files and has a port of its own, leased in [leases]. */
    private fun TestScope.controller(): TaskController {
        var opened = 0
        return TaskController(backgroundScope) { scope, _ ->
            opened++
            val setup =
                AgentSetup(
                    TaskId("t$opened"),
                    SessionFiles(storage, StoragePath("s$opened")),
                    RequestPlan(model, listOf(PromptBlock("identity", "test")), listOf(tool.def)),
                    ToolRegistry(listOf(tool), ToolGroup.entries),
                    PolicyEngine { _, _, _ -> Verdict.Allow },
                    IntentResolver { _, _, _ -> ActionIntent(IntentKind.READ) },
                    screen = LeasedScreen(port(), leases),
                    clock = Clock { testScheduler.currentTime },
                    timeSource = testScheduler.timeSource,
                )
            val session = AppTaskSession(setup, StandardTestDispatcher(testScheduler), SurfacePlan.Main(reason = null))
            val settings = TaskStarted(SecurityLevel.STANDARD, unattended = false)
            StartedTask(session, session.start(SessionId("s$opened"), settings, scope))
        }
    }

    /** Sends a command whose screen call hangs, stops the run, and lets the stop deadline pass. */
    private fun TestScope.stopGivenUp(tasks: TaskController) {
        tasks.send("wait for it")
        runCurrent()
        assertEquals(1, active)
        tasks.stop(StopCause.USER)
        advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
        runCurrent()
        assertEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
    }

    /** The refused call never reached a port, and what the run heard withholds why. */
    private fun assertRefusedOnce() {
        assertEquals("the refused call never reached a port", 1, entered)
        assertEquals("one call in the display at a time", 1, highest)
        assertEquals(listOf(LoopTexts().reasonWithheld), refusals)
    }

    @Test
    fun theNextRunOfTheTaskIsRefusedTheDisplayWhileTheStoppedRunsCallIsUnderWay() =
        runTest {
            val tasks = controller()
            try {
                stopGivenUp(tasks)
                tasks.send("go on")
                runCurrent()
                assertEquals(Phase.Done, tasks.shownPhase)
                assertRefusedOnce()
            } finally {
                gate.complete(Unit)
                runCurrent()
            }
        }

    @Test
    fun aNewTaskOnTheSameDisplayIsRefusedItWhileTheStoppedRunsCallIsUnderWay() =
        runTest {
            val tasks = controller()
            try {
                stopGivenUp(tasks)
                tasks.newTask()
                runCurrent()
                tasks.send("something else")
                runCurrent()
                assertEquals(Phase.Done, tasks.shownPhase)
                assertRefusedOnce()
            } finally {
                gate.complete(Unit)
                runCurrent()
            }
        }

    @Test
    fun onceTheStoppedRunsCallReturnedTheNextRunHasTheDisplay() =
        runTest {
            val tasks = controller()
            try {
                stopGivenUp(tasks)
                gate.complete(Unit)
                runCurrent()
                tasks.send("go on")
                runCurrent()
                assertEquals(Phase.Done, tasks.shownPhase)
                assertEquals("the next run's call reached the port", 2, entered)
                assertEquals(1, highest)
                assertEquals(emptyList<String>(), refusals)
            } finally {
                gate.complete(Unit)
                runCurrent()
            }
        }

    /** The phase the view shows, or `null` while it shows no task. */
    private val TaskController.shownPhase: Phase?
        get() = view.value.chat?.phase
}
