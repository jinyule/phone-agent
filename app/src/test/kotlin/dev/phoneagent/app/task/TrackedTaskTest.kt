package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The tasks the computer follows by their id: which ones it finds, their phase, and its cancel. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class TrackedTaskTest {
    private val phone = FakeTask()
    private val computer = FakeTask(id = RUN)
    private val tool = FakeTask(id = PC)
    private val external = FakeExternal()
    private val opening = Phase.Running(1, 1)

    private fun TestScope.controller(): TaskController =
        TaskController(backgroundScope) { _, options ->
            if (options == TaskOptions()) phone.started else computer.started
        }.also {
            it.serve(external)
            runCurrent()
        }

    /** The task the computer started in [tasks] with "open settings". */
    private fun TestScope.started(tasks: TaskController): TrackedTask {
        val call = async { tasks.run("open settings", TaskOptions(unattended = true)) }
        runCurrent()
        return (call.getCompleted() as RunStart.Started).task
    }

    /** The computer's tool task in [tasks]' slot, its first run published and shown. */
    private suspend fun TestScope.claimed(tasks: TaskController): FakeRuntime {
        assertTrue(tasks.claimForClient(PC, tool))
        external.latest.value = tool.run
        external.open = PC
        tool.run.phase.value = Phase.Running(1, 1)
        runCurrent()
        return tool.run
    }

    /** [of]'s first turn, from its start to its end, and its run done. */
    private fun TestScope.finishTurn(of: FakeTask) {
        of.append(TurnStarted(1))
        of.append(command("open settings"))
        of.append(TurnEnded(1, TurnEndReason.COMPLETED))
        of.run.phase.value = Phase.Done
        runCurrent()
    }

    @Test
    fun theTaskTheComputerStartedRunsUntilItsCommandIsTakenThenGoesByItsRun() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            assertEquals("its run is idle, its command not taken yet", Phase.Idle, computer.run.phase.value)
            assertEquals(opening, task.phase.value)

            computer.append(TurnStarted(1))
            computer.run.phase.value = Phase.Running(1, 2)
            runCurrent()
            assertEquals("the turn opened, the command not in it yet", opening, task.phase.value)
            computer.append(command("open settings"))
            runCurrent()
            assertEquals("the command taken, the run's phase", Phase.Running(1, 2), task.phase.value)

            computer.append(TurnEnded(1, TurnEndReason.FAILED))
            computer.run.phase.value = Phase.Idle
            runCurrent()
            assertEquals("idle after a turn that failed: its run's phase", Phase.Idle, task.phase.value)
        }

    @Test
    fun aTaskTheComputerStartedThatStopsBeforeItsCommandIsTakenIsStopped() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            tasks.stop()
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @Test
    fun theComputerFindsTheTasksItFollowsAndNoOther() =
        runTest {
            val tasks = controller()
            tasks.send("open mail")
            runCurrent()
            assertNull("the chat's task", tasks.find(TASK))

            phone.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            val task = started(tasks)
            assertSame(task, tasks.find(RUN))
            assertNull("another id", tasks.find(PC))

            finishTurn(computer)
            assertTrue(tasks.claimForClient(PC, tool))
            assertNull("one that gave way", tasks.find(RUN))
            assertSame(tool, tasks.find(PC)?.session)
        }

    @Test
    fun aTaskIsFoundNoMoreOnceTheUserOpenedANewTask() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            finishTurn(computer)
            assertSame(task, tasks.find(RUN))

            tasks.newTask()
            runCurrent()
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertNull(tasks.find(RUN))
            assertEquals("its phase stays its own", Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @Test
    fun aTaskThatGaveWayShowsItsRunsPhaseUntilItStopped() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            finishTurn(computer)
            assertTrue(tasks.claimForClient(PC, tool))
            runCurrent()
            assertEquals("its stop not through yet", Phase.Done, task.phase.value)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @Test
    fun theComputersToolTaskRunsUntilItsFirstRunIsOut() =
        runTest {
            val tasks = controller()
            assertTrue(tasks.claimForClient(PC, tool))
            runCurrent()
            assertEquals(opening, tasks.find(PC)?.phase?.value)
        }

    @Test
    fun theComputersToolTaskIsFoundWithThePhaseOfItsLatestRun() =
        runTest {
            val tasks = controller()
            claimed(tasks)
            val found = tasks.find(PC)
            assertEquals(Phase.Running(1, 1), found?.phase?.value)

            val next = FakeRuntime(PC)
            tool.runs += next
            external.latest.value = next
            next.phase.value = Phase.Waiting(WaitReason.USER, null)
            runCurrent()
            assertEquals(Phase.Waiting(WaitReason.USER, null), found?.phase?.value)
        }

    @Test
    fun cancellingStopsTheTasksRunAndReturnsOnceItStopped() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            val cancel = async { task.cancel() }
            runCurrent()
            assertEquals(listOf(StopCause.USER), computer.run.stops)
            assertFalse("until its run stopped", cancel.isCompleted)

            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertTrue(cancel.isCompleted)
            assertEquals(Phase.Stopped(StopCause.USER), task.phase.value)
            assertEquals(0, external.pauses)
        }

    @Test
    fun onceCancellingReturnedThePhaseIsStoppedBeforeTheFollowerRuns() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            assertEquals(opening, task.phase.value)
            computer.run.phase.value = Phase.Stopped(StopCause.USER)

            task.cancel()
            assertEquals("told by the cancel itself", Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @Test
    fun onceCancellingTheComputersToolTaskReturnedItsPhaseIsStoppedBeforeTheFollowerRuns() =
        runTest {
            val run = tool.run
            run.phase.value = Phase.Running(1, 1)
            // The server ends the task: it returns once the run has stopped.
            val task =
                TrackedTask(PC, tool, commanded = false) {
                    run.phase.value = Phase.Stopped(StopCause.USER)
                    run
                }
            task.ran(run)
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                task.follow(MutableStateFlow(TaskView()), MutableStateFlow(task))
            }
            assertEquals(Phase.Running(1, 1), task.phase.value)

            task.cancel()
            assertEquals("told by the cancel itself", Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that cancels as it is read
    @Test
    fun aPhaseReadBeforeTheCancelDoesNotPutItsStopBack() =
        runTest {
            val run = computer.run
            run.phase.value = Phase.Running(1, 1)
            val task = TrackedTask(RUN, computer, commanded = false)
            var cancelled: Phase? = null
            var reads = 0
            // The follower reads Running; before it shows it, the cancel stops the run and returns.
            val phase =
                object : StateFlow<Phase> by run.phase {
                    override val value: Phase
                        get() {
                            val read = run.phase.value
                            if (++reads == 1) {
                                run.phase.value = Phase.Stopped(StopCause.USER)
                                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    task.cancel()
                                    cancelled = task.phase.value
                                }
                            }
                            return read
                        }
                }
            task.ran(
                object : TaskRuntime by run {
                    override val phase: StateFlow<Phase> = phase
                },
            )
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                task.follow(MutableStateFlow(TaskView()), MutableStateFlow(task))
            }

            assertEquals("the cancel returned stopped", Phase.Stopped(StopCause.USER), cancelled)
            assertEquals("and the follower did not put it back", Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @Test
    fun cancellingATaskThatGaveWayLeavesTheTaskInTheSlotAlone() =
        runTest {
            val tasks = controller()
            val task = started(tasks)
            tasks.send("open mail")
            runCurrent()
            computer.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals(listOf("open mail"), phone.run.followups)

            val cancel = async { task.cancel() }
            runCurrent()
            assertTrue(cancel.isCompleted)
            assertEquals("stopped once, by the command", listOf(StopCause.USER), computer.run.stops)
            assertEquals(emptyList<StopCause>(), phone.run.stops)
        }

    @Test
    fun cancellingTheComputersToolTaskEndsItWithoutPausingTheComputer() =
        runTest {
            val tasks = controller()
            val run = claimed(tasks)
            val found = tasks.find(PC)
            found?.cancel()
            assertEquals(listOf(PC), external.ends)
            assertEquals(listOf(StopCause.USER), run.stops)
            assertEquals(0, external.pauses)
            assertNull(external.open)
        }

    @Test
    fun followingEndsOnceTheTaskIsNoLongerShownAndItsRunStopped() =
        runTest {
            val session = FakeTask(id = RUN)
            val task = TrackedTask(RUN, session, commanded = false).also { it.ran(session.run) }
            val tracked = MutableStateFlow<TrackedTask?>(task)
            val job = following(task, tracked)
            tracked.value = null
            runCurrent()
            assertTrue("its run goes on", job.isActive)
            session.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertTrue(job.isCompleted)
            assertEquals(Phase.Stopped(StopCause.USER), task.phase.value)
        }

    @Test
    fun aTaskWithoutARunIsFollowedOnlyWhileItIsShown() =
        runTest {
            val task = TrackedTask(PC, tool, commanded = false)
            val tracked = MutableStateFlow<TrackedTask?>(task)
            val job = following(task, tracked)
            assertTrue(job.isActive)
            tracked.value = null
            runCurrent()
            assertTrue("nothing of it can change any more", job.isCompleted)
        }

    @Test
    fun itsPhaseIsThatOfItsLatestRunAlone() =
        runTest {
            val first = computer.run
            val task = TrackedTask(RUN, computer, commanded = false).also { it.ran(first) }
            following(task, MutableStateFlow(task))
            val next = FakeRuntime(RUN)
            task.ran(next)
            runCurrent()
            next.phase.value = Phase.Running(2, 1)
            runCurrent()
            assertEquals(Phase.Running(2, 1), task.phase.value)
            first.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertEquals("the run before is not the task's any more", Phase.Running(2, 1), task.phase.value)
        }

    @Test
    fun aRunAfterAStoppedOneShowsItsOwnPhase() =
        runTest {
            val first = computer.run
            first.phase.value = Phase.Stopped(StopCause.USER)
            val task = TrackedTask(RUN, computer, commanded = false).also { it.ran(first) }
            following(task, MutableStateFlow(task))
            assertEquals(Phase.Stopped(StopCause.USER), task.phase.value)

            val next = FakeRuntime(RUN)
            next.phase.value = Phase.Running(2, 1)
            task.ran(next)
            runCurrent()
            assertEquals("the stop before is not the next run's", Phase.Running(2, 1), task.phase.value)
        }

    @Test
    fun aRunAfterAStoppedOneThatStopsBeforeItIsReadShowsItsOwnStop() =
        runTest {
            val first = computer.run
            first.phase.value = Phase.Stopped(StopCause.USER)
            val task = TrackedTask(RUN, computer, commanded = false).also { it.ran(first) }
            following(task, MutableStateFlow(task))
            assertEquals(Phase.Stopped(StopCause.USER), task.phase.value)

            val next = FakeRuntime(RUN)
            next.phase.value = Phase.Running(2, 1)
            task.ran(next)
            next.phase.value = Phase.Stopped(StopCause.SHUTDOWN)
            runCurrent()
            assertEquals("the next run's own stop", Phase.Stopped(StopCause.SHUTDOWN), task.phase.value)
        }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that cancels as it is read
    @Test
    fun aStopEqualToTheRunBeforesIsNotPutBackByAPhaseReadBeforeIt() =
        runTest {
            val first = computer.run
            val firstStop = Phase.Stopped(StopCause.USER)
            first.phase.value = firstStop
            val task = TrackedTask(RUN, computer, commanded = false).also { it.ran(first) }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                task.follow(MutableStateFlow(TaskView()), MutableStateFlow(task))
            }
            runCurrent()
            assertSame(firstStop, task.phase.value)

            // The next run runs; the follower reads that, and before it shows it, the run stops for
            // the user as the first one did, and the cancel returns.
            val next = FakeRuntime(RUN)
            next.phase.value = Phase.Running(2, 1)
            val nextStop = Phase.Stopped(StopCause.USER)
            var reads = 0
            var cancelled: Phase? = null
            val seen = mutableListOf<Phase>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                task.phase.collect { if (cancelled != null) seen += it }
            }
            val phase =
                object : StateFlow<Phase> by next.phase {
                    override val value: Phase
                        get() {
                            val read = next.phase.value
                            if (++reads == 1) {
                                next.phase.value = nextStop
                                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    task.cancel()
                                    cancelled = task.phase.value
                                }
                            }
                            return read
                        }
                }
            task.ran(
                object : TaskRuntime by next {
                    override val phase: StateFlow<Phase> = phase
                },
            )
            runCurrent()

            assertEquals("the cancel returned stopped", nextStop, cancelled)
            assertEquals("nothing after it put the run back", emptyList<Phase>(), seen.filter { it != nextStop })
            assertEquals(nextStop, task.phase.value)
        }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that ends the task as it is read
    @Test
    fun theToolTasksStopEqualToTheRunBeforesIsNotPutBackByAPhaseReadBeforeIt() =
        runTest {
            val first = tool.run
            val firstStop = Phase.Stopped(StopCause.USER)
            first.phase.value = firstStop
            val second = FakeRuntime(PC)
            second.phase.value = Phase.Running(2, 1)
            val secondStop = Phase.Stopped(StopCause.USER)
            var current = first
            // The run the server ended the task with: the one the controller took.
            var last: TaskRuntime = first
            val task =
                TrackedTask(PC, tool, commanded = false) {
                    current.phase.value = secondStop
                    last
                }
            task.ran(first)
            task.cancel()
            assertEquals(firstStop, task.phase.value)
            current = second

            var cancelled: Phase? = null
            var armed = true
            // The follower reads the second run running; before it shows it, the task ends.
            val phase =
                object : StateFlow<Phase> by second.phase {
                    override val value: Phase
                        get() {
                            val read = second.phase.value
                            if (armed) {
                                armed = false
                                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    task.cancel()
                                    cancelled = task.phase.value
                                }
                            }
                            return read
                        }
                }
            last =
                object : TaskRuntime by second {
                    override val phase = phase
                }
            task.ran(last)
            val following =
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    task.follow(MutableStateFlow(TaskView()), MutableStateFlow(task))
                }

            assertEquals("the cancel returned stopped", secondStop, cancelled)
            assertEquals("the phase read before it did not put it back", secondStop, task.phase.value)
            following.cancel()
        }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that lets the next run in as it is read
    @Test
    fun theToolTasksStopReadOfARunBeforeTheCurrentOneDoesNotReplaceTheCurrentRunsStop() =
        runTest {
            val first = tool.run
            val firstStop = Phase.Stopped(StopCause.USER)
            first.phase.value = firstStop
            val next = FakeRuntime(PC)
            val nextStop = Phase.Stopped(StopCause.SHUTDOWN)
            next.phase.value = nextStop
            // The task has ended and the server is gone (the ender has no run to give); its latest
            // run is not followed yet.
            val task = TrackedTask(PC, tool, commanded = false) { null }
            var onRead: (() -> Unit)? = null
            val phase =
                object : StateFlow<Phase> by first.phase {
                    override val value: Phase
                        get() {
                            val read = first.phase.value
                            onRead?.invoke()
                            return read
                        }
                }
            task.ran(
                object : TaskRuntime by first {
                    override val phase = phase
                },
            )
            val following =
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    task.follow(MutableStateFlow(TaskView()), MutableStateFlow(task))
                }
            runCurrent()
            assertEquals(firstStop, task.phase.value)
            // The cancel reads the old run's stop; meanwhile the follower takes the next run and shows its stop.
            onRead = {
                onRead = null
                task.ran(next)
                runCurrent()
                assertEquals(
                    "the next run's stop is shown while the cancel holds the old one",
                    nextStop,
                    task.phase.value,
                )
            }
            task.cancel()

            assertEquals("the old run's stop did not replace the current run's", nextStop, task.phase.value)
            following.cancel()
        }

    /** [task] followed while [tracked] says so, with a view that never changes; the follow's job. */
    private fun TestScope.following(
        task: TrackedTask,
        tracked: StateFlow<TrackedTask?>,
    ): Job =
        backgroundScope
            .launch(start = CoroutineStart.UNDISPATCHED) {
                task.follow(MutableStateFlow(TaskView()), tracked)
            }.also { runCurrent() }
}

private val RUN = TaskId("run-1")
private val PC = TaskId("pc-1")
