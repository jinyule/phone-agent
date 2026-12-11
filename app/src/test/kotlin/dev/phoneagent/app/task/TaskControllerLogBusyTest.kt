@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The next run of a task after a stop given up at its deadline, under core's real runtime and the
 * app's [AppTaskSession]: while a write of the stopped run is still under way, the next run cannot
 * open the log; the command is given back with [TaskProblem.STILL_SAVING] and goes through once
 * that write ended. A write of the stopped run that ends after the next run took the log over
 * shows nothing on the next run's view.
 */
@RunWith(AndroidJUnit4::class)
class TaskControllerLogBusyTest {
    private val storage = InMemoryStoragePort()
    private val files = SessionFiles(storage, StoragePath("s1"))
    private val gate = CompletableDeferred<Unit>()
    private val held = CompletableDeferred<Unit>()

    /** A controller whose one task logs into [files], every run of it through one [AppTaskSession]. */
    private fun TestScope.controller(model: FakeChatModel): TaskController =
        TaskController(backgroundScope) { scope, _ ->
            val setup =
                AgentSetup(
                    TaskId("t1"),
                    files,
                    RequestPlan(model, listOf(PromptBlock("identity", "test")), emptyList()),
                    ToolRegistry(emptyList(), ToolGroup.entries),
                    PolicyEngine { _, _, _ -> Verdict.Allow },
                    IntentResolver { _, _, _ -> ActionIntent(IntentKind.INPUT) },
                    clock = Clock { testScheduler.currentTime },
                    timeSource = testScheduler.timeSource,
                )
            val session = AppTaskSession(setup, StandardTestDispatcher(testScheduler), SurfacePlan.Main(reason = null))
            val settings = TaskStarted(SecurityLevel.STANDARD, unattended = false)
            StartedTask(session, session.start(SessionId("s1"), settings, scope))
        }

    /** Holds the run's next append of a record of [type] (in flight) until [gate] completes. */
    private fun holdAppendOf(type: String) {
        storage.beforeAppendOf = { bytes ->
            if ("\"type\":\"$type\"" in bytes.decodeToString()) {
                storage.beforeAppendOf = {}
                held.complete(Unit)
                gate.await()
            }
        }
    }

    /** Holds the run's next flush (not in flight) until [gate] completes. */
    private fun holdNextFlush() {
        storage.beforeAppendOf = { bytes ->
            if ("\"type\":\"turn/start\"" in bytes.decodeToString()) {
                storage.beforeAppendOf = {}
                storage.beforeSync = {
                    storage.beforeSync = {}
                    held.complete(Unit)
                    gate.await()
                }
            }
        }
    }

    /** Sends [command], stops the run once it is held, and lets the stop deadline pass. */
    private suspend fun TestScope.stopHeld(
        tasks: TaskController,
        command: String,
    ) {
        tasks.send(command)
        held.await()
        runCurrent()
        tasks.stop(StopCause.USER)
        advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
        runCurrent()
        assertEquals(Phase.Stopped(StopCause.USER), tasks.shownPhase)
    }

    private suspend fun commands(): List<List<Part>> =
        SessionStore.read(files).records.mapNotNull { (it.event as? UserMessage)?.parts }

    @Test
    fun aCommandSentWhileTheStoppedRunStillWritesTheLogIsGivenBackAndGoesThroughOnceTheWriteEnded() =
        runTest {
            val tasks = controller(FakeChatModel().answers("ok"))
            holdAppendOf("turn/start")
            stopHeld(tasks, "first")

            tasks.send("go on")
            runCurrent()
            val refused = tasks.view.value
            assertEquals(TaskProblem.STILL_SAVING, refused.problem)
            assertEquals(listOf("go on"), refused.unsent.commands)
            assertFalse("the command given back is no work", refused.busy)
            assertEquals(Phase.Stopped(StopCause.USER), refused.chat?.phase)

            gate.complete(Unit)
            runCurrent()
            val back = tasks.takeUnsent()
            assertEquals(listOf("go on"), back)
            assertEquals(emptyList<String>(), tasks.view.value.unsent.commands)
            tasks.send(back.single())
            runCurrent()
            assertNull(tasks.view.value.problem)
            assertEquals(Phase.Done, tasks.shownPhase)
            assertEquals(listOf(listOf(Part.Text("go on"))), commands())
        }

    @Test
    fun commandsGivenBackStayInOrderAcrossANewTask() =
        runTest {
            val tasks = controller(FakeChatModel().answers("ok"))
            holdAppendOf("turn/start")
            stopHeld(tasks, "first")

            tasks.send("one")
            tasks.send("two")
            runCurrent()
            assertEquals(listOf("one", "two"), tasks.view.value.unsent.commands)
            tasks.newTask()
            runCurrent()
            assertNull("the new task shows no chat yet", tasks.view.value.chat)
            assertEquals(listOf("one", "two"), tasks.takeUnsent())
            gate.complete(Unit)
            runCurrent()
        }

    @Test
    fun aFlushOfTheStoppedRunThatEndsAfterTheNextRunTookTheLogOverShowsNothingOnTheNextRun() =
        runTest {
            val tasks = controller(FakeChatModel().answers("ok"))
            holdNextFlush()
            stopHeld(tasks, "first")

            tasks.send("go on")
            runCurrent()
            assertEquals(Phase.Done, tasks.shownPhase)
            val shown = tasks.view.value

            gate.complete(Unit)
            runCurrent()
            assertEquals("the flush that failed late changed nothing shown", shown, tasks.view.value)
            assertNull(tasks.view.value.problem)
            // The stopped run had appended its command before the held flush.
            assertEquals(listOf(listOf(Part.Text("first")), listOf(Part.Text("go on"))), commands())
        }

    /** The phase the view shows, or `null` while it shows no task. */
    private val TaskController.shownPhase: Phase?
        get() = view.value.chat?.phase
}
