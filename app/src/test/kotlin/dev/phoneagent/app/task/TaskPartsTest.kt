package dev.phoneagent.app.task

import android.content.Context
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidAppCatalog
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.RefDiffAnalyzer
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The parts every task of the app is built from. */
@RunWith(AndroidJUnit4::class)
class TaskPartsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A tuning of the policy other than the default. */
    private val tuning = PolicyTuning(unknownReachCells = 1, gestureFrameMs = 70)

    @Test
    fun eachNewSessionHasItsOwnIdAndTheDirectoryNamedAfterIt() {
        val storage = sessionStorage(context)
        val first = NewSession.of(storage)
        val second = NewSession.of(storage)
        assertNotEquals(first.id, second.id)
        for (session in listOf(first, second)) {
            assertSame(storage, session.files.storage)
            assertEquals(StoragePath(session.id.value), session.files.dir)
        }
    }

    @Test
    fun sessionsLiveInTheAppsFilesDirectory() =
        runBlocking {
            val storage = sessionStorage(context)
            val session = NewSession.of(storage)
            storage.writeAtomically(StoragePath("${session.id.value}/probe"), byteArrayOf(1))
            assertTrue(File(context.filesDir, "sessions/${session.id.value}/probe").isFile)
        }

    @Test
    fun aTaskDrivesTheMainDisplayWithoutHandOffSurfaces() {
        val device =
            TaskDevice.of(
                context,
                SurfacePlan.Main(reason = null),
                TaskId("test-task"),
                RefDiffAnalyzer(),
                tuning,
            )
        assertEquals(SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN), device.screen.surface)
        assertNull(device.surfaces)
        assertTrue(device.apps is AndroidAppCatalog)
    }

    @Test
    fun aTasksScreenJudgesSwipesByThePolicysTuningItIsGiven() {
        val device =
            TaskDevice.of(
                context,
                SurfacePlan.Main(reason = null),
                TaskId("test-task"),
                RefDiffAnalyzer(),
                tuning,
            )

        val port = (device.screen as LeasedScreen).port as AndroidScreen
        assertSame(tuning, port.tuning)
    }
}
