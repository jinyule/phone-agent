package dev.phoneagent.app.task

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import dev.phoneagent.app.R
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.ModelServices.TaskKey
import dev.phoneagent.app.model.ModelServices.TaskModelSettings
import dev.phoneagent.app.model.RoleModels
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.assembly.ProductAssembly
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.TaskStarted
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.Locale
import java.util.UUID

/** The locales the app's names are translated to (`res/values`, `res/values-zh-rCN`). */
private val NAME_LOCALES = listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)

/**
 * Gives the policy the app's package and its labels in every supported language so it can
 * recognize the app's launcher icon and accessibility service in system settings.
 *
 * It reads the names in each language and changes no locale (lint's `AppBundleLocaleChanges` is
 * about app bundles split by language; PhoneAgent is a sideloaded APK with every language in it).
 *
 * Its policy tuning is the default. Each task's port is built with the tuning of the config its
 * assembly is built from ([TaskDevice.of]), so the port judges a swipe by what the policy judged
 * it by: the press rules, and the cells a touch may go down in on a screen that does not say how
 * its display takes touches.
 */
@SuppressLint("AppBundleLocaleChanges")
internal fun productConfig(context: Context): ProductConfig {
    val labels =
        NAME_LOCALES.flatMapTo(linkedSetOf()) { locale ->
            val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
            val localized = context.createConfigurationContext(config)
            listOf(localized.getString(R.string.app_name), localized.getString(R.string.accessibility_service_label))
        }
    return ProductConfig(ownPackages = setOf(context.packageName), ownLabels = labels)
}

/**
 * Starts the app's tasks (phase1 §2.1), each in its own session directory
 * `filesDir/sessions/<session id>`, in this order:
 * - the main model from the saved settings, checked first, with its ChatGPT sign-in when it uses
 *   one ([problemFor]);
 * - the [steps] before the session: what the plan they make holds is given back when the start
 *   fails or is cancelled from then on; no session is made before they all let the start go on,
 *   nor once a stop cancelled the start meanwhile ([StartQuestions.cancel]);
 * - the main model, one per session, reading that session's blobs (model-layer §2), frozen for the
 *   task's life, holding its API key until its session is closed (a settings change applies to
 *   the next task);
 * - the product assembly over it ([assembler], which is [assemble] unless a test records the config
 *   it is given) with this app's [productConfig], pruning as for a smaller window when the main
 *   model's is the default nothing named ([WindowSource.DEFAULT]), retrying a failed
 *   request as many times as a debug build was told to with exactly those settings
 *   ([withRetryOverride]; release builds always retry as the product does);
 * - the device's parts where the plan puts the task ([TaskDevice]), built with the assembly's
 *   analyzer and loop limits and its config's policy tuning, each screen call under its display's
 *   lease in [leases] (the process's, [SurfaceLeases]); limits an agent display does not fit fail
 *   the start here, before the session has a directory ([screenPort]);
 * - the task at [level], attended unless the options say otherwise, its turns at most as long as
 *   the options say and never longer than the product's limit; its session directory is made
 *   here, by the first run.
 *
 * A start the options say is not [TaskOptions.planned] skips the steps: it runs on the main
 * display, as not chosen for want of an agent display, and asks nothing.
 *
 * The app's steps plan an agent display ([Tasks]); without a planner of their own, [StartSteps] run
 * every task on the main display, not as a fallback. Runtimes run on [work], under the scope they
 * are given. Blocking calls (storage, screen, catalog, helper, model) must not stay on [work]; each
 * port moves them to the IO dispatcher. One left on [work] could hold up the watch that ends a stop
 * at its deadline.
 * Making the launcher does no disk I/O (the chat's view model factory makes it on the main thread):
 * the sessions directory is found on [io] when the first task starts.
 */
@Suppress("LongParameterList") // Every part after the services has a default; tests name the few they change.
internal class AppTaskLauncher(
    private val context: Context,
    private val services: ModelServices,
    private val level: SecurityLevel = SecurityLevel.STANDARD,
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val steps: StartSteps = StartSteps(),
    private val leases: SurfaceLeases = SurfaceLeases.PROCESS,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val assembler: (ChatModel, ProductConfig) -> ProductAssembly = ::assemble,
) : TaskLauncher {
    private val adapters = services.adapters
    private val storage = lazy { sessionStorage(context) }

    override suspend fun start(
        scope: CoroutineScope,
        options: TaskOptions,
    ): StartedTask {
        var pendingKey: TaskKey? = null
        try {
            val models =
                withRetryOverride(
                    context,
                    models = {
                        val taken = services.takeTaskSettings() ?: throw TaskUnavailableException(TaskProblem.NO_MODEL)
                        pendingKey = taken.key
                        val problem =
                            TaskProblem.KEY_MISSING.takeIf { taken.keyMissing }
                                ?: services.problemFor(taken.settings.mainCredential())
                        if (problem != null) throw TaskUnavailableException(problem)
                        taken
                    },
                    settingsOf = { it.settings },
                )
            return startNew(scope, options, models).also { pendingKey = null }
        } finally {
            pendingKey?.release()
        }
    }

    private suspend fun startNew(
        scope: CoroutineScope,
        options: TaskOptions,
        models: Pair<TaskModelSettings, Int?>,
    ): StartedTask {
        val task = TaskId(UUID.randomUUID().toString())
        if (!options.planned) return startOn(SurfacePlan.Main(reason = null), task, models, scope, options)
        steps.prepare()
        val plan = steps.planner.plan(task)
        return plan.releasedUnlessDone {
            steps.checks.forEach { asked(it, plan) }
            steps.questions.ensureGoing()
            startOn(plan, task, models, scope, options)
        }
    }

    /**
     * Asks [check] about [plan] until its answer is not to ask again; [StartCancelledException]
     * when that answer ends the start.
     */
    private suspend fun asked(
        check: StartCheck,
        plan: SurfacePlan,
    ) {
        var outcome = StartOutcome.ASK_AGAIN
        while (outcome == StartOutcome.ASK_AGAIN) {
            val ask = check.question(plan) ?: return
            outcome = check.answered(steps.questions.ask(ask))
        }
        if (outcome == StartOutcome.CANCEL) throw StartCancelledException()
    }

    /**
     * Starts [task] where [plan] puts it, with the main model of the roles in [models] retrying a
     * failed request as many times as their count says (`null`: the product's default), its runtime
     * in [scope], opened as [options] say.
     */
    private suspend fun startOn(
        plan: SurfacePlan,
        task: TaskId,
        models: Pair<TaskModelSettings, Int?>,
        scope: CoroutineScope,
        options: TaskOptions,
    ): StartedTask {
        val (taken, retries) = models
        val session = NewSession.of(withContext(io) { storage.value })
        val roles = RoleModels(taken.settings, adapters)
        val model = roles.model(ModelRole.MAIN, sessionBlobs(session.files))
        val config = taskConfig(retries, roles.target(ModelRole.MAIN).model.windowSource == WindowSource.DEFAULT)
        val assembly = assembler(model, config)
        // The port judges swipes by the tuning the assembly's policy has.
        val device = TaskDevice.of(context, plan, task, assembly.analyzer, config.tuning, leases, assembly.loop)
        val setup = assembly.setup(task, session.files, device.screen, device.surfaces, device.apps)
        val limit = setup.config.maxStepsPerTurn
        val maxSteps = options.maxSteps?.coerceAtMost(limit) ?: limit
        val limited = setup.copy(config = setup.config.copy(maxStepsPerTurn = maxSteps))
        val credential = taken.settings.mainCredential()
        val started =
            AppTaskSession(limited, work, plan, taken.key, (credential as? Credential.ChatGptPlan)?.sessionRef) {
                services.problemFor(credential)
            }
        return StartedTask(started, started.start(session.id, TaskStarted(level, options.unattended), scope))
    }

    /**
     * [productConfig] for a main model whose context window is the default nothing named when
     * [windowGuessed] (pruned as a smaller one, [ProductConfig.windowGuessed]), with [retries] when
     * a debug build overrides them.
     */
    private fun taskConfig(
        retries: Int?,
        windowGuessed: Boolean,
    ): ProductConfig {
        val config = productConfig(context).copy(windowGuessed = windowGuessed)
        return if (retries == null) config else config.copy(retries = retries)
    }
}

/**
 * The steps of a task's start before its session is made, in this order: [prepare], which may end
 * the start by throwing [TaskUnavailableException]; where the task runs, by [planner]
 * ([SurfacePlan]); the [checks] in turn, each of which may ask the user one question through
 * [questions] and end the start with [StartCancelledException]. A stop through [questions] ends it
 * that way too, at its next question or before the session.
 */
internal class StartSteps(
    val prepare: suspend () -> Unit = {},
    val planner: SurfacePlanner = SurfacePlanner { SurfacePlan.Main(reason = null) },
    val questions: StartQuestions = StartQuestions(),
    val checks: List<StartCheck> = listOf(MainDisplayCheck),
)

/** [block]'s result; when it fails or is cancelled, what this plan holds is given back first. */
private suspend inline fun <T> SurfacePlan.releasedUnlessDone(block: () -> T): T {
    var done = false
    try {
        return block().also { done = true }
    } finally {
        if (!done) release()
    }
}

/** The images of the session in [files], for its main model; a missing one is an `IOException`. */
internal fun sessionBlobs(files: SessionFiles): BlobSource =
    BlobSource { ref -> files.blobs.get(ref) ?: throw FileNotFoundException("no blob $ref in ${files.dir}") }

/**
 * One task of the app on its [setup], where [plan] put it: the first run, the next ones on the
 * same log, the log. Every run uses the same parts (model, screen port, catalog), so snapshot ids
 * keep counting up within the task. [close] closes the screen port (`AndroidScreen.close`) and
 * gives back what the plan holds and releases the API key reserved for this task. A next run opens
 * only when [unavailable] names no problem, else it ends with [TaskUnavailableException].
 */
internal class AppTaskSession(
    /** What every run of the task runs with, its limits among them. */
    val setup: AgentSetup,
    private val work: CoroutineDispatcher,
    override val plan: SurfacePlan,
    private val key: TaskKey? = null,
    override val signIn: SecretRef? = null,
    private val unavailable: suspend () -> TaskProblem? = { null },
) : TaskSession {
    /** The task's first run, with a new session [sessionId] at [settings]. */
    suspend fun start(
        sessionId: SessionId,
        settings: TaskStarted,
        scope: CoroutineScope,
    ): TaskRuntime = AgentLoop.start(setup, sessionId, settings, working(scope))

    override suspend fun resume(scope: CoroutineScope): TaskRuntime {
        unavailable()?.let { throw TaskUnavailableException(it) }
        return AgentLoop.resume(setup, working(scope), afterStop = true)
    }

    override suspend fun log(): SessionLog = SessionStore.read(setup.files)

    override val cards: StepCards = StepCards.of(setup.registry)

    override suspend fun close() {
        try {
            closeSurface()
        } finally {
            key?.release()
        }
    }

    private suspend fun closeSurface() {
        // The port first, so no read starts any more. A read it gave up was cancelled then; one
        // still blocked in a call (it is not ended) may read the display given back until that call
        // returns (and the other calls of its step, ScreenObserver.capture), and drops what it found.
        (setup.screen as? AutoCloseable)?.close()
        plan.release()
    }

    override val lost: Flow<Unit> get() = plan.lost

    private fun working(scope: CoroutineScope): CoroutineScope = CoroutineScope(scope.coroutineContext + work)
}
