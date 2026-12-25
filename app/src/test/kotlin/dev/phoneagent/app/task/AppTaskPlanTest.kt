@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import android.content.Context
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SpillWatch
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/** How a task's start follows where it runs: its screen port, its manager, the display given back. */
@RunWith(AndroidJUnit4::class)
class AppTaskPlanTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val services by lazy { ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher()) }
    private val helper = FakeHelperCore(pid = 100)
    private val job = SupervisorJob()

    @Before
    fun keylessMainModel() {
        val settings =
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile = SettingsFixtures.local)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(SettingsFixtures.local.id, SettingsFixtures.MAIN)),
            )
        File(context.filesDir, ModelSettingsFile.NAME).writeText(Json.encodeToString(serializer(), settings))
    }

    private fun TestScope.surfaces(): HelperSurfaces {
        val source = FakeSource()
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(helper)
        runCurrent()
        return surfaces
    }

    private fun TestScope.onAgentDisplays(surfaces: HelperSurfaces): AppTaskLauncher =
        AppTaskLauncher(
            context,
            services,
            steps =
                StartSteps(
                    planner = DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler)),
                ),
        )

    @Test
    fun aTaskOnItsAgentDisplayReadsItBehindTheSpillWatchAndHandsOffThroughItsManager() =
        runTest {
            val surfaces = surfaces()

            val session = onAgentDisplays(surfaces).start(CoroutineScope(job), TaskOptions()).session as AppTaskSession

            val plan = session.plan as SurfacePlan.Agent
            assertEquals(plan.task, session.setup.taskId)
            assertTrue((session.setup.screen as LeasedScreen).port is SpillWatch)
            assertEquals(SurfaceRef(12, SurfaceKind.AGENT), session.setup.screen?.surface)
            assertSame(surfaces, session.setup.surfaces)
            job.cancelAndJoin()
        }

    /** Why a snapshot of [screen] failed. */
    private suspend fun refusal(screen: ScreenPort): String? =
        try {
            screen.snapshot()
            null
        } catch (unavailable: ScreenUnavailableException) {
            unavailable.message
        }

    @Test
    fun aTaskOnItsAgentDisplayHoldsThatDisplaysLeaseForItsCalls() =
        runTest {
            val leases = SurfaceLeases()
            val launcher =
                AppTaskLauncher(
                    context,
                    services,
                    steps =
                        StartSteps(
                            planner = DisplayPlanner(surfaces(), io = StandardTestDispatcher(testScheduler)),
                        ),
                    leases = leases,
                )
            val screen =
                checkNotNull(
                    (launcher.start(CoroutineScope(job), TaskOptions()).session as AppTaskSession).setup.screen,
                )
            val free = refusal(screen)

            assertTrue(leases.take(Display.DEFAULT_DISPLAY))
            assertEquals("the main display's lease does not hold it", free, refusal(screen))
            assertTrue(leases.take(12))
            assertEquals("display 12 is in use by another call", refusal(screen))
            job.cancelAndJoin()
        }

    @Test
    fun aTaskOnTheMainDisplayReadsItAndHasNoManager() =
        runTest {
            val main = SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)
            val launcher =
                AppTaskLauncher(context, services, steps = StartSteps(planner = { main }, checks = emptyList()))

            val session = launcher.start(CoroutineScope(job), TaskOptions()).session as AppTaskSession

            assertSame(main, session.plan)
            assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), session.setup.screen?.surface)
            assertNull(session.setup.surfaces)
            job.cancelAndJoin()
        }

    @Test
    fun aLauncherGivenNoPlannerRunsItsTasksOnTheMainDisplayNotAsAFallback() =
        runTest {
            val session =
                AppTaskLauncher(
                    context,
                    services,
                ).start(CoroutineScope(job), TaskOptions()).session as AppTaskSession

            assertEquals(SurfacePlan.Main(reason = null), session.plan)
            job.cancelAndJoin()
        }

    /**
     * How the start of a task whose loop has the limits [loop] ends, on an agent display or, not
     * [planned], on the main one: "started", or what refused it. The display is given back after both.
     */
    private suspend fun TestScope.startedWith(
        loop: LoopConfig,
        planned: Boolean = true,
    ): String {
        val surfaces = surfaces()
        val launcher =
            AppTaskLauncher(
                context,
                services,
                steps = StartSteps(planner = DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler))),
                assembler = { model, config -> assemble(model, config.copy(loop = loop)) },
            )
        val before = sessions().size
        val ended =
            try {
                launcher.start(CoroutineScope(job), TaskOptions(planned = planned)).session.close()
                "started"
            } catch (refused: IllegalArgumentException) {
                assertEquals("no session of a refused start", before, sessions().size)
                "${refused.message}"
            }
        assertEquals(emptySet<TaskId>(), surfaces.holders)
        return ended
    }

    /** The app's wait for an app the user gives back is 2 s; the loop must still be waiting then. */
    @Test
    fun aTaskStartsOnAnAgentDisplayOnlyWhenItsLoopWaitsLongerForATakeBackThanTheDisplayDoes() =
        runTest {
            val ended =
                mapOf(
                    "as long" to startedWith(LoopConfig(takeBackTimeoutMs = 2_000)),
                    "longer" to startedWith(LoopConfig(takeBackTimeoutMs = 2_001)),
                    "as long, on the main display" to
                        startedWith(LoopConfig(takeBackTimeoutMs = 2_000), planned = false),
                )

            assertEquals(
                mapOf(
                    "as long" to
                        "the display's takeBackWaitMs (2000) must be shorter than the loop's takeBackTimeoutMs (2000)",
                    "longer" to "started",
                    "as long, on the main display" to "started",
                ),
                ended,
            )
            job.cancelAndJoin()
        }

    /** A read of the agent display waits up to 2 s for a window and needs 1.5 s more. */
    @Test
    fun aTaskStartsOnAnAgentDisplayOnlyWhenItsLoopsOwnLookLeavesTimeForARead() =
        runTest {
            val ended =
                mapOf(
                    "too short" to startedWith(LoopConfig(recheckScreenTimeoutMs = 3_499)),
                    "long enough" to startedWith(LoopConfig(recheckScreenTimeoutMs = 3_500)),
                    "too short, on the main display" to
                        startedWith(LoopConfig(recheckScreenTimeoutMs = 3_499), planned = false),
                )

            assertEquals(
                mapOf(
                    "too short" to
                        "noWindowWaitMs (2000) must leave 1500 ms of readDeadlineMs (3499) for the reads",
                    "long enough" to "started",
                    "too short, on the main display" to "started",
                ),
                ended,
            )
            job.cancelAndJoin()
        }

    @Test
    fun aStartTheComputerMadeIsNotPlannedRunsOnTheMainDisplayAndAsksNothing() =
        runTest {
            var prepared = 0
            var planned = 0
            var asked = 0
            val check =
                object : StartCheck {
                    override suspend fun question(plan: SurfacePlan): StartAsk? {
                        asked++
                        return null
                    }
                }
            val steps =
                StartSteps(
                    prepare = { prepared++ },
                    planner = {
                        planned++
                        SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)
                    },
                    checks = listOf(check),
                )

            val started =
                AppTaskLauncher(
                    context,
                    services,
                    steps = steps,
                ).start(CoroutineScope(job), TaskOptions(planned = false))

            val session = started.session as AppTaskSession
            assertEquals(SurfacePlan.Main(reason = null), session.plan)
            assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), session.setup.screen?.surface)
            assertEquals(listOf(0, 0, 0), listOf(prepared, planned, asked))
            job.cancelAndJoin()
        }

    @Test
    fun aStartThatFailsOnceTheDisplayIsTakenGivesItBack() =
        runTest {
            val surfaces = surfaces()
            File(context.filesDir, "sessions").writeText("a file where the sessions' directory goes")

            val failure = runCatchingIo { onAgentDisplays(surfaces).start(CoroutineScope(job), TaskOptions()) }

            assertTrue("$failure", failure is IOException)
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            job.cancelAndJoin()
        }

    @Test
    fun whatPrepareThrowsEndsTheStartBeforeAnyDisplayIsAskedFor() =
        runTest {
            var planned = 0
            val launcher =
                AppTaskLauncher(
                    context,
                    services,
                    steps =
                        StartSteps(
                            planner = {
                                planned++
                                SurfacePlan.Main(reason = null)
                            },
                            prepare = { throw TaskUnavailableException(TaskProblem.UNEXPECTED) },
                        ),
                )

            val failure = runCatchingUnavailable { launcher.start(CoroutineScope(job), TaskOptions()) }

            assertEquals(TaskProblem.UNEXPECTED, failure?.reason)
            assertEquals(0, planned)
            job.cancelAndJoin()
        }

    @Test
    fun closingATaskGivesBackItsDisplay() =
        runTest {
            val surfaces = surfaces()
            val session = onAgentDisplays(surfaces).start(CoroutineScope(job), TaskOptions()).session

            session.close()

            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            job.cancelAndJoin()
        }

    @Test
    fun aTaskForWantOfAnAgentDisplayAsksFirstAndMakesItsSessionOnlyOnceTheUserGoesOn() =
        runTest {
            val questions = StartQuestions()
            val main = SurfacePlan.Main(SurfaceUnavailableReason.PROBE_FAILED)
            val launcher =
                AppTaskLauncher(context, services, steps = StartSteps(planner = { main }, questions = questions))

            var session: TaskSession? = null
            val asked =
                answering(questions, StartOption.CONTINUE) {
                    session =
                        launcher.start(CoroutineScope(job), TaskOptions()).session
                }

            assertEquals(
                listOf(
                    StartAsk(
                        StartTopic.MAIN_DISPLAY,
                        listOf(StartOption.CONTINUE, StartOption.CANCEL),
                        SurfaceUnavailableReason.PROBE_FAILED,
                    ),
                ),
                asked.map { it.first.ask },
            )
            assertEquals("no session while it was asked", listOf(emptyList<String>()), asked.map { it.second })
            assertSame(main, session?.plan)
            assertEquals(1, sessions().size)
            job.cancelAndJoin()
        }

    @Test
    fun aStartTheUserCancelsMakesNoSessionAndGivesBackTheDisplay() =
        runTest {
            val surfaces = surfaces()
            val questions = StartQuestions()
            val launcher =
                AppTaskLauncher(
                    context,
                    services,
                    steps =
                        StartSteps(
                            planner = DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler)),
                            questions = questions,
                            checks = listOf(AlwaysAsks()),
                        ),
                )

            var cancelled: StartCancelledException? = null
            val asked =
                answering(questions, StartOption.CANCEL) {
                    cancelled =
                        runCatchingCancelled { launcher.start(CoroutineScope(job), TaskOptions()) }
                }

            assertEquals(1, asked.size)
            assertTrue("$cancelled", cancelled is StartCancelledException)
            assertEquals(emptyList<String>(), sessions())
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            job.cancelAndJoin()
        }

    @Test
    fun aStartStoppedBeforeItsSessionMakesNoneAndGivesBackTheDisplay() =
        runTest {
            val surfaces = surfaces()
            val questions = StartQuestions()
            val displays = DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler))
            // The controller's stop while the display is planned, with no question to ask after it.
            val stoppedMeanwhile = SurfacePlanner { task -> displays.plan(task).also { questions.cancel() } }
            val steps = StartSteps(planner = stoppedMeanwhile, questions = questions)
            val launcher = AppTaskLauncher(context, services, steps = steps)

            val cancelled = runCatchingCancelled { launcher.start(CoroutineScope(job), TaskOptions()) }

            assertTrue("$cancelled", cancelled is StartCancelledException)
            assertEquals(emptyList<String>(), sessions())
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            assertNull("nothing asked", questions.current.value)
            job.cancelAndJoin()
        }

    /**
     * The user goes on at the last question and a stop comes before the start goes on to its
     * session (the answer resumes the start in a later dispatch): no session, the display back.
     */
    @Test
    fun aStopAfterTheLastAnswerAndBeforeTheSessionCancelsTheStart() =
        runTest {
            val surfaces = surfaces()
            val questions = StartQuestions()
            val check = AlwaysAsks()
            val launcher =
                AppTaskLauncher(
                    context,
                    services,
                    steps =
                        StartSteps(
                            planner = DisplayPlanner(surfaces, io = StandardTestDispatcher(testScheduler)),
                            questions = questions,
                            checks = listOf(check),
                        ),
                )
            val user =
                backgroundScope.launch {
                    questions.current.filterNotNull().collect { question ->
                        questions.answer(question.id, StartOption.CONTINUE)
                        questions.cancel()
                    }
                }

            val cancelled = runCatchingCancelled { launcher.start(CoroutineScope(job), TaskOptions()) }
            user.cancel()

            assertEquals("the user went on", listOf(StartOption.CONTINUE), check.answers)
            assertTrue("$cancelled", cancelled is StartCancelledException)
            assertEquals(emptyList<String>(), sessions())
            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            job.cancelAndJoin()
        }

    @Test
    fun theChecksAreAskedInTurnAndACheckMayAskAgain() =
        runTest {
            val questions = StartQuestions()
            val first = AlwaysAsks(outcomes = mutableListOf(StartOutcome.ASK_AGAIN, StartOutcome.GO))
            val second = AlwaysAsks()
            val launcher =
                AppTaskLauncher(
                    context,
                    services,
                    steps =
                        StartSteps(
                            planner = { SurfacePlan.Main(reason = null) },
                            questions = questions,
                            checks = listOf(first, second, MainDisplayCheck),
                        ),
                )

            val asked =
                answering(questions, StartOption.CONTINUE) { launcher.start(CoroutineScope(job), TaskOptions()) }

            assertEquals(listOf(1L, 2L, 3L), asked.map { it.first.id })
            assertEquals(listOf(StartOption.CONTINUE, StartOption.CONTINUE), first.answers)
            assertEquals(listOf(StartOption.CONTINUE), second.answers)
            assertEquals("no fourth question: the main display was chosen", null, questions.current.value)
            job.cancelAndJoin()
        }

    /** A check that asks every time, and answers its [outcomes] in turn (GO once they run out). */
    private class AlwaysAsks(
        private val outcomes: MutableList<StartOutcome> = mutableListOf(),
    ) : StartCheck {
        val answers = mutableListOf<StartOption>()

        override suspend fun question(plan: SurfacePlan): StartAsk =
            StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL))

        override suspend fun answered(option: StartOption): StartOutcome {
            answers += option
            return outcomes.removeFirstOrNull() ?: super.answered(option)
        }
    }

    /**
     * Runs [block] while answering every question [questions] asks with [option], as the user
     * would; the questions asked, each with the session directories there were as it was asked.
     */
    private suspend fun TestScope.answering(
        questions: StartQuestions,
        option: StartOption,
        block: suspend () -> Unit,
    ): List<Pair<StartQuestion, List<String>>> {
        val asked = mutableListOf<Pair<StartQuestion, List<String>>>()
        val user =
            backgroundScope.launch {
                questions.current.filterNotNull().collect { question ->
                    asked += question to sessions()
                    questions.answer(question.id, option)
                }
            }
        try {
            block()
        } finally {
            user.cancel()
        }
        return asked
    }

    /** The session directories made so far. */
    private fun sessions(): List<String> =
        File(context.filesDir, "sessions")
            .list()
            .orEmpty()
            .toList()

    /** The [StartCancelledException] [block] throws, `null` when it returns. */
    private suspend fun runCatchingCancelled(block: suspend () -> Unit): StartCancelledException? =
        try {
            block()
            null
        } catch (expected: StartCancelledException) {
            expected
        }

    /** The [IOException] [block] throws, `null` when it returns. */
    private suspend fun runCatchingIo(block: suspend () -> Unit): IOException? =
        try {
            block()
            null
        } catch (expected: IOException) {
            expected
        }

    /** The [TaskUnavailableException] [block] throws, `null` when it returns. */
    private suspend fun runCatchingUnavailable(block: suspend () -> Unit): TaskUnavailableException? =
        try {
            block()
            null
        } catch (expected: TaskUnavailableException) {
            expected
        }
}
