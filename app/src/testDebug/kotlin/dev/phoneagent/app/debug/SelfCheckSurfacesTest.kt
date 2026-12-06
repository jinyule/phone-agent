@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.debug

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.adapters.surface.ready
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The debug self-checks use the app's agent displays and keep off a task's: the steps that make a
 * display stop as `busy` while a task the user started holds one.
 */
@RunWith(AndroidJUnit4::class)
class SelfCheckSurfacesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val source = FakeSource()
    private val device = FakeDevice()
    private val users = TaskId("a-users-task")

    private val helper = FakeHelperCore(pid = 100)

    /** The app's displays, with the product's limit of one, [holder] holding it unless it is `null`. */
    private suspend fun TestScope.appSurfaces(holder: TaskId?): HelperSurfaces {
        val surfaces = helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(helper)
        runCurrent()
        holder?.let { surfaces.ready(it) }
        AppSurfaces.install(context, surfaces)
        return surfaces
    }

    private fun creates(): Int = helper.calls.count { it.startsWith("createDisplay") }

    @Test
    fun theStepsThatMakeADisplayStopWhileAUsersTaskHoldsOne() =
        runTest {
            val surfaces = appSurfaces(users)
            val steps =
                mapOf(
                    "surfaces open" to { SurfaceSelfCheck.run(context, "open", null) },
                    "surfaces p3" to { SurfaceSelfCheck.run(context, "p3", null) },
                    "surfaces diag" to { SurfaceSelfCheck.run(context, "diag", null) },
                    "spills open" to { SpillSelfCheck.run(context, "open", null) },
                )

            val ends = steps.mapValues { (_, run) -> run() }

            for ((name, lines) in ends) {
                assertEquals("$name: $lines", "FAIL: busy", lines.last())
                assertTrue("$name: $lines", lines.any { it.startsWith("busy: FAILED") })
            }
            assertEquals("the self-checks made no display", setOf(users), surfaces.holders)
        }

    @Test
    fun theDiagnosisDisplayKeepsTasksAndTheOtherStepsFromTheLimitUntilItIsReleased() =
        runTest {
            val surfaces = appSurfaces(holder = null)

            val held = SurfaceDiagnosis.take(surfaces, SelfCheckSteps())
            val holders = surfaces.holders
            val found = surfaces.displayOf(SurfaceDiagnosis.task)
            val refused = surfaces.agentDisplay(users)
            val p3 = SurfaceSelfCheck.run(context, "p3", null)
            val released = SurfaceSelfCheck.run(context, "diag-release", null)
            val afterRelease = surfaces.agentDisplay(users)

            assertEquals(setOf(SurfaceDiagnosis.task), holders)
            assertEquals(found, held)
            assertEquals(SurfaceUnavailableReason.CREATE_FAILED, (refused as? SurfaceAllocation.Unavailable)?.reason)
            assertEquals("$p3", "FAIL: p3", p3.last())
            assertTrue("$p3", p3.any { it.startsWith("p3: FAILED") && "CREATE_FAILED" in it })
            assertEquals("$released", "PASS", released.last())
            assertTrue("$afterRelease", afterRelease is SurfaceAllocation.Ready)
            assertEquals(setOf(users), surfaces.holders)
        }

    @Test
    fun theDiagnosisGetsNoDisplayWhileTheSelfChecksTaskHoldsThePlaceOfTheLimit() =
        runTest {
            val surfaces = appSurfaces(SurfaceSelfCheck.task)
            val createsBefore = creates()

            val lines = SurfaceSelfCheck.run(context, "diag", null)

            assertEquals("$lines", "FAIL: diag", lines.last())
            assertTrue("$lines", lines.any { it.startsWith("diag: FAILED") && "CREATE_FAILED" in it })
            assertEquals(setOf(SurfaceSelfCheck.task), surfaces.holders)
            assertEquals("no display made", createsBefore, creates())
        }

    @Test
    fun cleanupGivesBackTheDiagnosisDisplayToo() =
        runTest {
            val surfaces = appSurfaces(holder = null)
            SurfaceDiagnosis.take(surfaces, SelfCheckSteps())
            val held = surfaces.holders

            val lines = SurfaceSelfCheck.run(context, "cleanup", null)

            assertEquals(setOf(SurfaceDiagnosis.task), held)
            assertEquals("$lines", "PASS", lines.last())
            assertEquals(emptySet<TaskId>(), surfaces.holders)
        }

    @Test
    fun aDisplayOfTheSelfChecksOwnTaskIsNoReasonToStop() =
        runTest {
            val mine = TaskId("self-check")
            val surfaces = appSurfaces(mine)
            val steps = SelfCheckSteps()

            assertSame(surfaces, steps.freeSurfaces(context, setOf(mine)))
            assertNull(steps.freeSurfaces(context, setOf(TaskId("another-self-check"))))
            assertEquals(
                listOf("busy: FAILED 1 task(s) hold an agent display; run this once none does", "FAIL: busy"),
                steps.lines(),
            )
        }
}
