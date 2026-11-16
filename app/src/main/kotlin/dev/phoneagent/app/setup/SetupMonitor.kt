package dev.phoneagent.app.setup

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.LaunchReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where the automatic launches stand: the last [report], and how many [rounds] of them ended. */
internal data class LaunchMark(
    val report: LaunchReport?,
    val rounds: Long,
)

/** Where the setup's facts come from. */
internal interface FactSource {
    /** The facts now; may read the disk, so never on the main thread. */
    fun read(): SetupFacts

    /** The launches now, from memory only: on any thread. */
    fun launches(): LaunchMark

    /** Emits when a fact or [launches] may have changed; while collected, it watches what has a callback. */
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
 * collapse into one. A read that fails is logged by its class and leaves the state as it was; the
 * next change or refresh reads again. Watching that fails is logged by its class too; the next
 * refresh, or the next collector after the last one left, watches again. [diagnose] makes "copy
 * diagnostics" of a state.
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

    /** The launches when the user asked to retry, until a round ended, a report came or a helper. */
    @Volatile
    private var retry: Retry? = null

    private class Retry(
        val before: LaunchMark,
    )

    /** The setup now, or `null` before the first read. */
    val state: StateFlow<SetupState?> =
        merge(watched(), refreshes)
            .onStart { emit(Unit) }
            .conflate()
            .mapNotNull {
                val facts = readOrNull() ?: return@mapNotNull null
                SetupState(facts, steps.evaluate(facts), retrying(facts, source.launches()))
            }.flowOn(io)
            .stateIn(scope, SharingStarted.WhileSubscribed(config.keepWatchingMs), null)

    /**
     * [source]'s changes. When watching fails (a registration threw: in the screens' scope it would
     * end the process), they read once more, as a fact may read otherwise while nothing watches
     * (Wi-Fi then awaits no answer), then wait for the next refresh and watch again.
     */
    private fun watched(): Flow<Unit> =
        source.changes.retryWhen { failed, _ ->
            val again = failed is Exception && failed !is CancellationException
            if (again) {
                // Its message may hold a setting's value: only its class.
                Log.w(TAG, "cannot watch the setup: ${failed.javaClass.name}")
                emit(Unit)
                refreshes.first()
            }
            again
        }

    /** The facts now, or `null` when reading them failed: in the screens' scope it would end the process. */
    @Suppress("TooGenericExceptionCaught") // System services may throw anything; the next read may work.
    private fun readOrNull(): SetupFacts? =
        try {
            source.read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            // Its message may hold a setting's value: only its class.
            Log.w(TAG, "cannot read the setup: ${failed.javaClass.name}")
            null
        }

    private fun retrying(
        facts: SetupFacts,
        launches: LaunchMark,
    ): Boolean {
        val asked = retry ?: return false
        val waiting = !facts.helperConnected && launches == asked.before
        if (!waiting) retry = null
        return waiting
    }

    /** Reads the facts again, for what has no callback (the permission): when the screen comes back. */
    fun refresh() {
        refreshes.tryEmit(Unit)
    }

    /**
     * [SetupAction.RETRY_LAUNCH]: the user asked for a helper launch now; returns at once. The
     * state is [SetupState.retrying] until a round of launches ends or reports (not every end
     * reports), or a helper connects. It waits from the launches as they are now, which the state
     * last read may lag.
     */
    fun retry() {
        retry = Retry(source.launches())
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

private const val TAG = "PhoneAgentSetup"
