@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.service.TaskService
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tool.ToolResult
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager

/**
 * A stop reaches the app's view within the runtime's deadline, under core's real runtime, when the
 * run's tool ignores its cancellation: the view shows [Phase.Stopped] at the deadline, though the
 * log still has the stopped run's turn open. That turn is no work: the task is idle, the service
 * lets go, and a new task can be started. The next command opens the next run, which repairs the
 * log as after a crash. The tool let go afterwards writes nothing into any log. A run stopped by a
 * log that takes no writes leaves its turn open too, and the task is idle the same way.
 */
@RunWith(AndroidJUnit4::class)
class TaskControllerStopDeadlineTest {
    private val storage = InMemoryStoragePort()
    private val entered = CompletableDeferred<Unit>()
    private val gate = CompletableDeferred<Unit>()
    private val tool =
        FakeTool("tap", RiskClass.WRITE, timeoutMs = 3_600_000) { _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { gate.await() }
            ToolResult.ok("done")
        }
    private val model = FakeChatModel().calls(FakeChatModel.call("c1", "tap")).answers("ok")

    /** The log of the task opened [n]th (from 1). */
    private fun files(n: Int) = SessionFiles(storage, StoragePath("s$n"))

    /**
     * A controller whose tasks share [model] and [tool]; the task opened nth logs into [files] n.
     * Each task is opened after [opening] returns, and handed to the controller as [wrap] makes it.
     */
    private fun TestScope.controller(
        opening: suspend () -> Unit = {},
        wrap: (StartedTask) -> StartedTask = { it },
    ): TaskController {
        var opened = 0
        return TaskController(backgroundScope) { scope, _ ->
            opening()
            opened++
            val setup =
                AgentSetup(
                    TaskId("t$opened"),
                    files(opened),
                    RequestPlan(model, listOf(PromptBlock("identity", "test")), listOf(tool.def)),
                    ToolRegistry(listOf(tool), ToolGroup.entries),
                    PolicyEngine { _, _, _ -> Verdict.Allow },
                    IntentResolver { _, _, _ -> ActionIntent(IntentKind.INPUT) },
                    clock = Clock { testScheduler.currentTime },
                    timeSource = testScheduler.timeSource,
                )
            val session = AppTaskSession(setup, StandardTestDispatcher(testScheduler), SurfacePlan.Main(reason = null))
            val settings = TaskStarted(SecurityLevel.STANDARD, unattended = false)
            wrap(StartedTask(session, session.start(SessionId("s$opened"), settings, scope)))
        }
    }

    /** [started], whose log reads wait for [release]. */
    private fun heldLog(
        started: StartedTask,
        release: CompletableDeferred<Unit>,
    ): StartedTask {
        val held =
            object : TaskSession by started.session {
                override suspend fun log(): SessionLog {
                    release.await()
                    return started.session.log()
                }
            }
        return StartedTask(held, started.runtime)
    }

    /** The phase the view shows, or `null` while it shows no task. */
    private val TaskController.shownPhase: Phase?
        get() = view.value.chat?.phase

    /**
     * Sends a command whose tool ignores the stop, runs [running] once the tool started, stops it,
     * and lets the default deadline pass.
     */
    private suspend fun TestScope.stopGivenUp(
        tasks: TaskController,
        running: () -> Unit = {},
    ) {
        tasks.send("tap it")
        entered.await()
        runCurrent()
        running()

        tasks.stop(StopCause.USER)
        advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS - 1)
        runCurrent()
        assertNotEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
        val shown = tasks.view.value
        assertTrue("the stopped run's turn is left open", shown.chat?.openTurn == true)
        val events = SessionStore.read(files(1)).records.map { it.event }
        assertTrue("no task/stopped", events.none { it is TaskStopped })
    }

    @Test
    fun aRunWhoseToolIgnoresTheStopShowsStoppedAtTheDeadlineAndTheNextCommandOpensTheNextRun() =
        runTest {
            val tasks = controller()
            stopGivenUp(tasks)
            assertFalse("a turn left open by a stopped run is no work", tasks.view.value.busy)
            assertEquals(TaskStatus.IDLE, tasks.view.value.status)

            tasks.send("go on")
            runCurrent()
            assertEquals(Phase.Done, tasks.shownPhase)
            gate.complete(Unit)
            runCurrent()
            val next = SessionStore.read(files(1)).records.map { it.event }
            val resumed = next.indexOfFirst { it is SessionResumed }
            assertEquals(
                "the turn the stop left open ends FAILED in the repair",
                TurnEndReason.FAILED,
                (next[resumed - 1] as TurnEnded).reason,
            )
            assertEquals(
                "the next run's turn ends the log; the tool let go wrote nothing after it",
                TurnEnded(2, TurnEndReason.COMPLETED),
                next.last(),
            )
        }

    @Test
    fun aCommandQueuedBeforeAGivenUpStopDoesNotRunInTheNextRun() =
        runTest {
            val tasks = controller()
            stopGivenUp(tasks) {
                tasks.send(QUEUED)
                runCurrent()
            }
            tasks.send("go on")
            runCurrent()
            assertEquals(Phase.Done, tasks.shownPhase)
            assertTrue(
                "the command queued before the stop reached no request",
                model.requests.none { QUEUED in it.toString() },
            )
            val events = SessionStore.read(files(1)).records.map { it.event }
            val resumed = events.indexOfFirst { it is SessionResumed }
            assertEquals(
                "the next run clears it first",
                InboxSpliced(InboxQueue.NEXT_TURN, removed = 1),
                events[resumed + 1],
            )
            gate.complete(Unit)
            runCurrent()
        }

    @Test
    fun aNewTaskCanBeStartedWhileTheGivenUpRunIsStillStuckAndItsLateWritesReachNoLog() =
        runTest {
            val tasks = controller()
            stopGivenUp(tasks)
            val old = SessionStore.read(files(1)).records

            tasks.newTask()
            runCurrent()
            assertNull("the view no longer follows the given-up run", tasks.view.value.chat)
            tasks.send("something else")
            runCurrent()
            assertEquals(Phase.Done, tasks.shownPhase)
            val fresh = SessionStore.read(files(2)).records
            assertTrue("a new task, not the next run of the old one", fresh.none { it.event is SessionResumed })

            gate.complete(Unit)
            runCurrent()
            assertEquals("the old log is fenced", old, SessionStore.read(files(1)).records)
            assertEquals("the new task's log is not the old run's", fresh, SessionStore.read(files(2)).records)
        }

    @Test
    fun theServiceLetsGoOfTheForegroundAndTheWakeLockOnceTheStopIsGivenUp() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val tasks = controller()
            Tasks.install(context, tasks)
            val main = shadowOf(Looper.getMainLooper())
            var service: TaskService? = null
            stopGivenUp(tasks) {
                service =
                    Robolectric
                        .buildService(TaskService::class.java, Intent(context, TaskService::class.java))
                        .create()
                        .startCommand(0, 1)
                        .get()
                main.idle()
                assertTrue("held while the run works", ShadowPowerManager.getLatestWakeLock().isHeld)
            }
            main.idle()
            val shadow = shadowOf(checkNotNull(service))
            assertTrue(shadow.isStoppedBySelf)
            assertTrue(shadow.isForegroundStopped)
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            gate.complete(Unit)
            runCurrent()
        }

    @Test
    fun aStopThatCameWhileTheRunOpenedReachesItAndShowsWhileTheViewsFirstLogReadHangs() =
        runTest {
            val open = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var opened: StartedTask? = null
            val tasks =
                controller({ open.await() }) { started ->
                    opened = started
                    heldLog(started, release)
                }
            tasks.send("tap it")
            runCurrent()
            assertTrue("the run is being opened", tasks.view.value.starting)
            tasks.stop()
            try {
                open.complete(Unit)
                runCurrent()
                val run = checkNotNull(opened).runtime
                assertEquals("the stop reached the run", Phase.Stopped(StopCause.USER), run.phase.value)
                assertEquals("and shows, the log read still hanging", Phase.Stopped(StopCause.USER), tasks.shownPhase)
                assertFalse("the command sent before the stop was dropped", entered.isCompleted)
                assertFalse(tasks.view.value.busy)
            } finally {
                release.complete(Unit)
                runCurrent()
            }
            assertEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
        }

    @Test
    fun aStopSentWhileTheViewsFirstLogReadHangsReachesTheRunWithinTheDeadline() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var opened: StartedTask? = null
            val tasks =
                controller { started ->
                    opened = started
                    heldLog(started, release)
                }
            tasks.send("tap it")
            try {
                runCurrent()
                val run = checkNotNull(opened).runtime
                tasks.stop()
                advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
                runCurrent()
                assertEquals("the read does not hold the stop back", Phase.Stopped(StopCause.USER), run.phase.value)
                assertEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
            } finally {
                release.complete(Unit)
                gate.complete(Unit)
                runCurrent()
            }
            assertEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
        }

    @Test
    fun aServiceThatStoppedItselfDoesNotStopTheNextTasksFirstCommandWhenItIsDestroyed() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val tasks = controller()
            Tasks.install(context, tasks)
            val main = shadowOf(Looper.getMainLooper())
            var old: ServiceController<TaskService>? = null
            try {
                stopGivenUp(tasks) {
                    old =
                        Robolectric
                            .buildService(TaskService::class.java, Intent(context, TaskService::class.java))
                            .create()
                            .startCommand(0, 1)
                    main.idle()
                }
                main.idle()
                val service = checkNotNull(old)
                assertTrue(shadowOf(service.get()).isStoppedBySelf)
                tasks.newTask()
                runCurrent()
                assertNull(tasks.shownPhase)
                tasks.send("something else")
                assertTrue("the new task's command is work", tasks.view.value.busy)
                service.destroy()
                old = null
                runCurrent()
                assertEquals("the new task's command ran", Phase.Done, tasks.shownPhase)
            } finally {
                old?.destroy()
                gate.complete(Unit)
                runCurrent()
            }
        }

    @Test
    fun aRunStoppedByALogThatTakesNoWritesLeavesItsTurnOpenAndTheTaskIdle() =
        runTest {
            var turnWritten = false
            storage.beforeAppendOf = { bytes ->
                if (turnWritten) storage.failAppend = true
                if ("\"type\":\"turn/start\"" in bytes.decodeToString()) turnWritten = true
            }
            val tasks = controller()
            tasks.send("tap it")
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.ERROR), tasks.shownPhase)
            val shown = tasks.view.value
            assertTrue("the failed run's turn is left open", shown.chat?.openTurn == true)
            assertFalse("a turn left open by a stopped run is no work", shown.busy)
            assertEquals(TaskStatus.IDLE, shown.status)

            tasks.newTask()
            runCurrent()
            assertNull("a new task can be started", tasks.view.value.chat)
        }

    private companion object {
        const val QUEUED = "queued before the stop"
    }
}
