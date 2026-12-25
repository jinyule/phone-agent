package dev.phoneagent.app.task

import android.content.Context
import dev.phoneagent.app.adapters.screen.AndroidAppCatalog
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.AppCatalog
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.storage.FileStoragePort
import java.io.File
import java.util.UUID

/** Where the sessions of the app's tasks live: `filesDir/sessions`, one directory per session. */
internal fun sessionStorage(context: Context): StoragePort =
    FileStoragePort(File(context.filesDir, SESSIONS_DIR).toPath())

/**
 * A new session in [storage]: a random id, and the directory named after it.
 *
 * @property id the session's id.
 * @property files its directory.
 */
internal class NewSession private constructor(
    val id: SessionId,
    val files: SessionFiles,
) {
    companion object {
        /** A new session in [storage]. */
        fun of(storage: StoragePort): NewSession {
            val id = SessionId(UUID.randomUUID().toString())
            return NewSession(id, SessionFiles(storage, StoragePath(id.value)))
        }
    }
}

/**
 * What a task drives on this device, built the same way for every task the app runs: the plan's
 * ScreenPort ([screenPort]), built with the task's analyzer so its fingerprints and diffs follow
 * what the task's model reads, each of its calls under its display's lease ([LeasedScreen]); on an
 * agent display, its manager for the runtime's handoffs; and the app catalog.
 *
 * @property screen the ScreenPort.
 * @property surfaces where hand-offs go; `null` on the main display.
 * @property apps the installed apps.
 */
internal class TaskDevice(
    val screen: ScreenPort,
    val surfaces: SurfaceManager?,
    val apps: AppCatalog,
) {
    companion object {
        /**
         * The parts of [task] where [plan] puts it, its screen text analysed by [analyzer], its
         * swipes judged by [tuning], the task's policy's own ([screenPort]), and its screen calls
         * under the leases of [leases] (the process's: the app's tasks and the computer's share
         * the displays). [loop] is the task's loop's own limits, which an agent display must fit
         * ([screenPort]); the main display does not read them.
         */
        @Suppress("LongParameterList") // The task, where it runs, and the parts its assembly gives the port.
        fun of(
            context: Context,
            plan: SurfacePlan,
            task: TaskId,
            analyzer: SnapshotAnalyzer,
            tuning: PolicyTuning,
            leases: SurfaceLeases = SurfaceLeases.PROCESS,
            loop: LoopConfig = LoopConfig(),
        ): TaskDevice {
            val surfaces = (plan as? SurfacePlan.Agent)?.surfaces
            val port = screenPort(context, plan, task, analyzer, tuning, loop)
            return TaskDevice(
                LeasedScreen(port, leases, surfaces?.taskLease(task)),
                surfaces = surfaces,
                apps = AndroidAppCatalog(context),
            )
        }
    }
}

private const val SESSIONS_DIR = "sessions"
