package dev.phoneagent.app.task

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.service.ModelFailureNotice
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The process's [TaskController]: the chat and [dev.phoneagent.app.service.TaskService] share it.
 * It lives as long as the process, on the main thread; a failure nobody handled is logged by class
 * only (a message may quote a screen or the user's words) and ends nothing else.
 */
internal object Tasks {
    private const val TAG = "PhoneAgentTask"

    @Volatile
    private var instance: Pair<Context, TaskController>? = null

    private var watching: Job? = null

    /** The process-wide controller (one per application object, so tests get fresh ones). */
    fun of(context: Context): TaskController {
        val app = context.applicationContext
        return instance?.takeIf { it.first === app }?.second
            ?: synchronized(this) {
                instance?.takeIf { it.first === app }?.second
                    ?: controller(app)
            }
    }

    /** Makes [controller] the controller of [context]'s application. */
    @VisibleForTesting
    fun install(
        context: Context,
        controller: TaskController,
    ) {
        synchronized(this) { use(context.applicationContext, controller, scope()) }
    }

    /** A controller whose launcher asks its questions where the controller shows them. */
    private fun controller(app: Context): TaskController {
        val questions = StartQuestions()
        val scope = scope()
        val controller =
            TaskController(
                scope,
                questions,
                AppTaskLauncher(app, ModelServices.of(app), steps = StartSteps(questions = questions)),
            )
        use(app, controller, scope)
        return controller
    }

    private fun use(
        app: Context,
        controller: TaskController,
        scope: CoroutineScope,
    ) {
        watching?.cancel()
        watching = scope.launch(start = CoroutineStart.UNDISPATCHED) { ModelFailureNotice(app).watch(controller.view) }
        instance = app to controller
    }

    private fun scope(): CoroutineScope {
        val failures = CoroutineExceptionHandler { _, failure -> logFailure(failure) }
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + failures)
    }

    private fun logFailure(failure: Throwable) {
        Log.w(TAG, "task work failed (${failure.javaClass.name})")
    }
}
