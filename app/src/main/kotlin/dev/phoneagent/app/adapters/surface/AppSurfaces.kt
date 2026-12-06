package dev.phoneagent.app.adapters.surface

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.phoneagent.app.helper.ClientHelperSource
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.service.AgentAccessibility
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * The process's [HelperSurfaces]: the tasks, the setup and the debug self-checks share it, so
 * that [SurfaceConfig.maxDisplays] and one handoff at a time hold across all of them. Made on first
 * use with the product's [SurfaceConfig], one per application object (tests get fresh ones); it
 * follows the helper and the accessibility service for the process's life, its frames on a thread
 * of its own. A failure nobody handled is logged by class only.
 */
internal object AppSurfaces {
    private const val TAG = "PhoneAgentSurfaces"

    @Volatile
    private var instance: Pair<Context, HelperSurfaces>? = null

    /** The app's agent displays. */
    fun of(context: Context): HelperSurfaces {
        val app = context.applicationContext
        return instance?.takeIf { it.first === app }?.second
            ?: synchronized(this) {
                instance?.takeIf { it.first === app }?.second
                    ?: create(app).also { instance = app to it }
            }
    }

    /** Makes [surfaces] the agent displays of [context]'s application. */
    @VisibleForTesting
    fun install(
        context: Context,
        surfaces: HelperSurfaces,
    ) {
        synchronized(this) { instance = context.applicationContext to surfaces }
    }

    private fun create(app: Context): HelperSurfaces {
        val frames = HandlerThread("agent-display-frames").apply { start() }
        val failures =
            CoroutineExceptionHandler {
                _,
                failure,
                ->
                Log.w(TAG, "surface work failed (${failure.javaClass.name})")
            }
        return HelperSurfaces(
            ClientHelperSource(HelperClient.of(app)),
            AndroidSurfaceDevice(app, Handler(frames.looper), AgentAccessibility.host),
            CoroutineScope(SupervisorJob() + failures),
            SurfaceConfig(),
        )
    }
}
