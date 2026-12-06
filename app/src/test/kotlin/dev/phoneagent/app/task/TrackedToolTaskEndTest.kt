package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The computer ending its tool task through the server ([TrackedTask.cancel] with an ender): the
 * stop shown is that of the run the server ended the task with, also before the controller took it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class TrackedToolTaskEndTest {
    private val tool = FakeTask(id = PC)

    @Test
    fun theToolTasksCancelTellsTheStopOfTheRunItEndedWithBeforeTheControllerTookThatRun() =
        runTest {
            val first = tool.run
            val firstStop = Phase.Stopped(StopCause.USER)
            first.phase.value = firstStop
            val last = FakeRuntime(PC)
            val lastStop = Phase.Stopped(StopCause.ERROR)
            last.phase.value = lastStop
            // The server ended the task with a run the controller has yet to take.
            val task = TrackedTask(PC, tool, commanded = false) { last }
            task.ran(first)
            val shown = MutableStateFlow<TrackedTask?>(task)
            val follower = following(task, shown)
            assertEquals(firstStop, task.phase.value)

            task.cancel()
            assertEquals("told by the cancel itself", lastStop, task.phase.value)
            shown.value = null // the follower looks again
            runCurrent()
            assertEquals("the follower goes by that run from then on", lastStop, task.phase.value)
            assertTrue("and is done, that run having stopped", follower.isCompleted)
        }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that ends the task as it is read
    @Test
    fun aPhaseReadOfARunBeforeTheOneTheToolTaskEndedWithIsNotShownOverItsStop() =
        runTest {
            val first = tool.run
            first.phase.value = Phase.Running(1, 1)
            val last = FakeRuntime(PC)
            val lastStop = Phase.Stopped(StopCause.ERROR)
            last.phase.value = lastStop
            val task = TrackedTask(PC, tool, commanded = false) { last }
            var armed = false
            var cancelled: Phase? = null
            val seen = mutableListOf<Phase>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                task.phase.collect { if (cancelled != null) seen += it }
            }
            // The follower reads the first run's phase; before it shows it, the task ends with the last run.
            val phase =
                object : StateFlow<Phase> by first.phase {
                    override val value: Phase
                        get() {
                            val read = first.phase.value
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
            task.ran(
                object : TaskRuntime by first {
                    override val phase = phase
                },
            )
            val follower = following(task, MutableStateFlow(task))
            assertEquals(Phase.Running(1, 1), task.phase.value)

            armed = true
            first.phase.value = Phase.Running(1, 2)
            runCurrent()
            assertEquals("the cancel returned stopped", lastStop, cancelled)
            assertEquals("the phase read before it was not shown", emptyList<Phase>(), seen.filter { it != lastStop })
            assertEquals(lastStop, task.phase.value)
            follower.cancel()
        }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class) // a StateFlow that ends the task as it is read
    @Test
    fun aPhaseOfTheLastRunReadBeforeTheTaskEndedIsNotShownOverWhereTheRunEnded() =
        runTest {
            val last = tool.run
            last.phase.value = Phase.Running(1, 1)
            var armed = false
            var cancelled: Phase? = null
            val seen = mutableListOf<Phase>()
            lateinit var task: TrackedTask
            // The follower reads the run running; before it shows that, the run is done and the task ends with it.
            val phase =
                object : StateFlow<Phase> by last.phase {
                    override val value: Phase
                        get() {
                            val read = last.phase.value
                            if (armed) {
                                armed = false
                                last.phase.value = Phase.Done
                                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    task.cancel()
                                    cancelled = task.phase.value
                                }
                            }
                            return read
                        }
                }
            // The run as the controller has it, which is the one the server hands back.
            val run =
                object : TaskRuntime by last {
                    override val phase = phase
                }
            task = TrackedTask(PC, tool, commanded = false) { run }
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                task.phase.collect { if (cancelled != null) seen += it }
            }
            task.ran(run)
            val follower = following(task, MutableStateFlow(task))
            assertEquals(Phase.Running(1, 1), task.phase.value)

            armed = true
            last.phase.value = Phase.Running(1, 2)
            runCurrent()
            assertEquals("the cancel returned done", Phase.Done, cancelled)
            assertEquals("the phase read before it was not shown", emptyList<Phase>(), seen.filter { it != Phase.Done })
            assertEquals(Phase.Done, task.phase.value)

            last.phase.value = Phase.Stopped(StopCause.SHUTDOWN)
            runCurrent()
            assertEquals("a stop after it is shown", Phase.Stopped(StopCause.SHUTDOWN), task.phase.value)
            follower.cancel()
        }

    @Test
    fun aRunHandedBackStillRunningIsShownAsItsFollowerShowsItUpToWhereItEnds() =
        runTest {
            val last = tool.run
            last.phase.value = Phase.Running(1, 2)
            val task = TrackedTask(PC, tool, commanded = false) { last }
            task.ran(last)
            val follower = following(task, MutableStateFlow(task))

            task.cancel()
            assertEquals(Phase.Running(1, 2), task.phase.value)
            last.phase.value = Phase.Idle
            runCurrent()
            assertEquals("where it ended, once it did", Phase.Idle, task.phase.value)
            follower.cancel()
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

private val PC = TaskId("pc-1")
