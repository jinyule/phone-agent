@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import android.content.Context
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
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
        AppTaskLauncher(context, services, planner = DisplayPlanner(surfaces, StandardTestDispatcher(testScheduler)))

    @Test
    fun aTaskOnItsAgentDisplayReadsItBehindTheSpillWatchAndHandsOffThroughItsManager() =
        runTest {
            val surfaces = surfaces()

            val session = onAgentDisplays(surfaces).start(CoroutineScope(job)).session as AppTaskSession

            val plan = session.plan as SurfacePlan.Agent
            assertEquals(plan.task, session.setup.taskId)
            assertTrue(session.setup.screen is SpillWatch)
            assertEquals(SurfaceRef(12, SurfaceKind.AGENT), session.setup.screen?.surface)
            assertSame(surfaces, session.setup.surfaces)
            job.cancelAndJoin()
        }

    @Test
    fun aTaskOnTheMainDisplayReadsItAndHasNoManager() =
        runTest {
            val main = SurfacePlan.Main(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)
            val launcher = AppTaskLauncher(context, services, planner = { main })

            val session = launcher.start(CoroutineScope(job)).session as AppTaskSession

            assertSame(main, session.plan)
            assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), session.setup.screen?.surface)
            assertNull(session.setup.surfaces)
            job.cancelAndJoin()
        }

    @Test
    fun noTaskRunsOnAnAgentDisplayYetNorIsToldItRunsOnTheMainOneAsAFallback() =
        runTest {
            val session = AppTaskLauncher(context, services).start(CoroutineScope(job)).session as AppTaskSession

            assertEquals(SurfacePlan.Main(reason = null), session.plan)
            job.cancelAndJoin()
        }

    @Test
    fun aStartThatFailsOnceTheDisplayIsTakenGivesItBack() =
        runTest {
            val surfaces = surfaces()
            File(context.filesDir, "sessions").writeText("a file where the sessions' directory goes")

            val failure = runCatchingIo { onAgentDisplays(surfaces).start(CoroutineScope(job)) }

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
                    planner = {
                        planned++
                        SurfacePlan.Main(reason = null)
                    },
                    prepare = { throw TaskUnavailableException(TaskProblem.UNEXPECTED) },
                )

            val failure = runCatchingUnavailable { launcher.start(CoroutineScope(job)) }

            assertEquals(TaskProblem.UNEXPECTED, failure?.reason)
            assertEquals(0, planned)
            job.cancelAndJoin()
        }

    @Test
    fun closingATaskGivesBackItsDisplay() =
        runTest {
            val surfaces = surfaces()
            val session = onAgentDisplays(surfaces).start(CoroutineScope(job)).session

            session.close()

            assertEquals(emptySet<TaskId>(), surfaces.holders)
            assertEquals(listOf(11, 12), helper.released)
            job.cancelAndJoin()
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
