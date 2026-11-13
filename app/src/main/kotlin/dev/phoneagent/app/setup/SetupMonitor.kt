package dev.phoneagent.app.setup

import android.content.Context
import android.os.SystemClock
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.LaunchReport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where the setup's facts come from. */
internal interface FactSource {
    /** The facts now; may read the disk, so never on the main thread. */
    fun read(): SetupFacts

    /** Emits when a fact may have changed; while collected, it watches what has a callback. */
    val changes: Flow<Unit>
}

/**
 * The facts read at one moment and the steps derived from them; [retrying] while a launch the user
 * asked for ([SetupMonitor.retry]) has not ended yet.
 */
internal data class SetupState(
    val facts: SetupFacts,
    val view: SetupView,
    val retrying: Boolean = false,
)

/**
 * The setup as it stands, for the screens (design §2): [state] reads the facts on [io] at first
 * collection and again at every change [source] reports or [refresh] asks for, and derives the
 * steps with [SetupSteps] under [config]. It watches only while collected, and
 * [SetupConfig.keepWatchingMs] after the last collector left. Reads that pile up while one runs
 * collapse into one. [diagnose] makes "copy diagnostics" of a state.
 *
 * None of what the user can do from here writes a setting: [retry] asks for a helper launch.
 */
internal class SetupMonitor(
    private val source: FactSource,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    config: SetupConfig,
    private val retryLaunch: () -> Unit,
    private val diagnose: (SetupState) -> String,
) {
    private val steps = SetupSteps(config)

    private val refreshes =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The launch report seen when the user asked to retry, until a later one or a helper came. */
    @Volatile
    private var retry: Retry? = null

    private class Retry(
        val before: LaunchReport?,
    )

    /** The setup now, or `null` before the first read. */
    val state: StateFlow<SetupState?> =
        merge(source.changes, refreshes)
            .onStart { emit(Unit) }
            .conflate()
            .map { source.read().let { facts -> SetupState(facts, steps.evaluate(facts), retrying(facts)) } }
            .flowOn(io)
            .stateIn(scope, SharingStarted.WhileSubscribed(config.keepWatchingMs), null)

    private fun retrying(facts: SetupFacts): Boolean {
        val asked = retry ?: return false
        val waiting = !facts.helperConnected && facts.launch == asked.before
        if (!waiting) retry = null
        return waiting
    }

    /** Reads the facts again, for what has no callback (the permission): when the screen comes back. */
    fun refresh() {
        refreshes.tryEmit(Unit)
    }

    /**
     * [SetupAction.RETRY_LAUNCH]: the user asked for a helper launch now; returns at once. The
     * state is [SetupState.retrying] until that launch reports or a helper connects.
     */
    fun retry() {
        retry = Retry(state.value?.facts?.launch)
        refresh()
        scope.launch(io) { retryLaunch() }
    }

    /** "Copy diagnostics" for the setup now, or `null` before the first read. */
    fun diagnostics(): String? = state.value?.let(diagnose)

    companion object {
        /** The app's monitor in [scope], over [AndroidFacts]. */
        fun of(
            context: Context,
            scope: CoroutineScope,
            io: CoroutineDispatcher = Dispatchers.IO,
            config: SetupConfig = SetupConfig(),
        ): SetupMonitor {
            val app = context.applicationContext
            return SetupMonitor(
                source = AndroidFacts.of(app, config),
                scope = scope,
                io = io,
                config = config,
                retryLaunch = { HelperAutoLaunch.retryNow(app) },
                diagnose = { state ->
                    SetupDiagnostics.text(state.facts, state.view, SystemClock.elapsedRealtime(), versionCode(app))
                },
            )
        }
    }
}
