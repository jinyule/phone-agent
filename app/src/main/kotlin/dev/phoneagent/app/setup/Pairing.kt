package dev.phoneagent.app.setup

import android.util.Log
import dev.phoneagent.app.adb.PairingOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Why the last pairing the user asked for did not pair (design §8.1). Kept by its name only. */
internal enum class PairingProblem {
    /** No pairing service was announced, also within the wait for one: the dialog is not open. */
    NO_SERVICE,

    /** Nothing answered at the port: the dialog was closed. */
    UNREACHABLE,

    /** The phone refused this attempt. */
    REJECTED,

    /** The code was not the dialog's current one. */
    WRONG_CODE,

    /** No answer in time. */
    TIMEOUT,

    /** TLS or the wire format failed, or something this app did not foresee. */
    ERROR,

    /** The identity to pair with could not be stored (the system key store). */
    KEY_STORE_FAILED,
}

/** What the pairing the user asked for is doing. */
internal enum class PairingStage {
    /** Nothing: no search for the dialog runs, no pairing. */
    IDLE,

    /** The dialog's port is searched for, until the search's deadline ([PairingSearch]). */
    SEARCHING,

    /** A code is being paired with. */
    PAIRING,
}

/**
 * Where the pairing the user asked for stands: its [stage], and the [problem] of the last try, if
 * any. [withoutNotifications]: the user went to pair while the pairing notification could not show
 * (design §3.3), so nothing was searched for and the page asks to turn it on first; kept through a
 * search and a try that fails, until the user is back with the notification able to show, or a
 * pairing succeeds.
 */
internal data class PairingState(
    val stage: PairingStage,
    val problem: PairingProblem?,
    val withoutNotifications: Boolean = false,
) {
    internal companion object {
        /** Nothing under way, nothing failed. */
        val IDLE: PairingState = PairingState(PairingStage.IDLE, null)
    }
}

/** Pairs with the dialog at a port of this device: the built-in adb client in the app, a fake in tests. */
internal fun interface PairingClient {
    suspend fun pair(
        port: Int,
        code: PairingDigits,
    ): PairingOutcome
}

/**
 * What a [Pairing.submit] tells the one who sent it, each under a lock as it says: none may suspend
 * or wait for another thread. Lock order: the submits', the search's, then whatever these take.
 */
internal interface SubmitListener {
    /** It is this submit's turn, before it tries; under the submits' lock. */
    fun accepted() {}

    /**
     * It paired: under the search's lock, once the search stopped and the stage is IDLE, so a
     * [Pairing.start] comes wholly after it.
     */
    fun paired() {}

    /**
     * It did not pair, or did not end (cancelled, or an [Error] went through), and the search runs:
     * under the search's lock, as the stage is written SEARCHING with [problem], so the next submit
     * comes after it. Not called with no search.
     */
    fun failed(problem: PairingProblem?) {}
}

/** The last [PairingProblem], kept across processes (design §2.4: `last_pairing_failure`). */
internal interface PairingNote {
    /** The problem kept, or `null`; may read the disk. */
    fun read(): PairingProblem?

    /** Keeps [problem], or forgets the one kept for `null`. */
    fun write(problem: PairingProblem?)
}

/**
 * The pairing the user asks for (design §3): [start] searches for the dialog's port ([search]);
 * [submit] pairs a code with a port the user typed or the one found, through [client]. Success
 * ends the search, forgets the last problem and calls [paired] (the app starts its automatic
 * helper launches, design §3.6); a failure keeps its problem in [note], and the search goes on.
 * One [submit] at a time; the next one waits. A code sent while another one is under way (one
 * replied to the notification and one typed in the app) is not paired once that one paired: the
 * pairing is done, and it ends as paired. Sent counts from when the caller took [pairings], before
 * its submit was scheduled. [state] begins with the problem [note] kept. The code is never logged,
 * kept or put anywhere but [client].
 */
internal class Pairing(
    private val client: PairingClient,
    private val search: PairingSearch,
    private val note: PairingNote,
    private val paired: () -> Unit,
    /**
     * Runs under the search's lock as a stage is about to be written: read from the search, or IDLE
     * as a pairing stopped it. Only tests replace it.
     */
    private val beforeStageWrite: () -> Unit = {},
) {
    private val oneAtATime = Mutex()

    /** Guarded by [oneAtATime] for writes: how many [submit]s paired. */
    @Volatile
    private var successes = 0
    private val current by lazy { MutableStateFlow(PairingState(PairingStage.IDLE, note.read())) }

    /** Where it stands; the first read reads [note]. */
    val state: StateFlow<PairingState> get() = current.asStateFlow()

    /** How many submits paired so far: what a code sent now is sent after ([submit]). */
    val pairings: Int get() = successes

    /**
     * The user goes to pair: the search starts, or goes on longer; the last problem is forgotten.
     * The stage is read from the search and written under its lock ([PairingSearch.whileSearching]),
     * and [asking] runs there too, only while the search does. A search that ended since it started
     * (its discovery ended at once, or a code sent meanwhile paired and stopped it) leaves the stage
     * idle and asks for nothing; one that ends after finds SEARCHING, which [searchEnded] makes
     * IDLE, and its end takes back what was asked. Lock order as [endStage]'s; [asking] must
     * neither suspend nor wait for another thread.
     */
    fun start(asking: () -> Unit = {}) {
        search.extend()
        note.write(null)
        search.whileSearching { searching ->
            val stage = if (searching) PairingStage.SEARCHING else PairingStage.IDLE
            beforeStageWrite()
            current.update { if (it.stage == PairingStage.PAIRING) it else it.copy(stage = stage, problem = null) }
            if (searching) asking()
        }
    }

    /**
     * The user went to pair while the notification cannot show ([PairingState.withoutNotifications]):
     * nothing is searched for, the last problem is kept.
     */
    fun withoutNotifications() {
        current.update { it.copy(withoutNotifications = true) }
    }

    /** The user is back and the notification can show: the page goes to pair as usual again. */
    fun notificationsBack() {
        current.update { it.copy(withoutNotifications = false) }
    }

    /**
     * The user is back at the pairing step: the search under way goes on longer; none is started
     * ([PairingSearch.extendIfSearching]).
     */
    fun touch() {
        search.extendIfSearching()
    }

    /**
     * Calls [ask] with the problem [state] keeps while a search is under way and the stage is
     * SEARCHING; under the search's lock, which its end takes to take the notification back: an
     * end before [ask] reads as no search, and nothing is asked; one after it takes back what
     * [ask] asked. With no search, the page alone shows the problem. Lock order as [endStage]'s;
     * [ask] must neither suspend nor wait for another thread.
     */
    fun askIfSearching(ask: (PairingProblem?) -> Unit) {
        search.whileSearching { searching ->
            val now = current.value
            if (searching && now.stage == PairingStage.SEARCHING) ask(now.problem)
        }
    }

    /**
     * The user unpairs: the search ends and the last problem is forgotten. A submit under way ends
     * as it does, and leaves the stage idle.
     */
    fun forget() {
        note.write(null)
        search.stop { current.update { if (it.stage == PairingStage.PAIRING) it else PairingState.IDLE } }
    }

    /**
     * The search ended ([PairingSearch]'s end, under its lock): nothing is searched for any more. A
     * submit under way then leaves the stage to [endStage].
     */
    fun searchEnded() {
        current.update { if (it.stage == PairingStage.SEARCHING) it.copy(stage = PairingStage.IDLE) else it }
    }

    /**
     * Pairs [code] with the dialog at [port], or, for `null`, at the port the search found or
     * finds within its wait. `null` when it paired, or when another submit paired since [after]
     * (the [pairings] the caller took as the code was sent): then nothing is tried, searched for
     * or changed, and [listener] hears nothing. Else it hears [SubmitListener.accepted] once it is
     * this submit's turn and before it tries; then the problem, which [state] shows too. A try
     * that is cancelled, or that throws an [Error] (one the client lets out, such as a class the
     * ROM lacks), leaves the stage where the search stands. The original failure goes on to the
     * caller, with any failure restoring the stage or notifying the listener suppressed; nothing
     * is kept in [note] for the interrupted try. Otherwise listener failures propagate as they
     * occur: [SubmitListener.failed] and [SubmitListener.paired] run after the outcome is stored
     * and the stage is updated. If [SubmitListener.paired] throws, the [paired] callback for
     * automatic helper launches is skipped. Paired, the search's end and the stage IDLE are
     * written under the search's lock ([PairingSearch.stop]): a [start] comes wholly before them
     * (its search ends with this one) or wholly after (a new one). [successes] counts it before any
     * of that shows: a code sent once the pairing shows as done is sent after it, and is tried.
     */
    suspend fun submit(
        code: PairingDigits,
        port: Int?,
        after: Int = successes,
        listener: SubmitListener = SILENT,
    ): PairingProblem? =
        oneAtATime.withLock {
            if (successes != after) return@withLock null
            listener.accepted()
            current.update { it.copy(stage = PairingStage.PAIRING, problem = null) }
            val problem = triedOrRestored(code, port, listener)
            if (problem == null) {
                successes++
                note.write(null)
                search.stop {
                    beforeStageWrite()
                    current.value = PairingState.IDLE
                    listener.paired()
                }
                paired()
            } else {
                note.write(problem)
                endStage(listener) { copy(stage = it, problem = problem) }
            }
            problem
        }

    @Suppress(
        "TooGenericExceptionCaught", // Only cancellation and errors escape tried.
        "SuspendFunSwallowedCancellation", // Rethrows the same object after restoring the stage without suspension.
    )
    private suspend fun triedOrRestored(
        code: PairingDigits,
        port: Int?,
        listener: SubmitListener,
    ): PairingProblem? =
        try {
            tried(client, search, code, port)
        } catch (interrupted: Throwable) {
            endInterruptedSubmit(listener, interrupted)
            throw interrupted
        }

    @Suppress("TooGenericExceptionCaught") // Any cleanup failure must travel with the original cause.
    private fun endInterruptedSubmit(
        listener: SubmitListener,
        interrupted: Throwable,
    ) {
        try {
            endStage(listener) { copy(stage = it) }
        } catch (cleanupFailure: Throwable) {
            interrupted.addSuppressed(cleanupFailure)
        }
    }

    /**
     * Writes where a [submit] that did not pair leaves the search, searching or idle, with [write],
     * and tells [listener] it failed while searching. The search's state is read and the stage
     * written under the search's lock ([PairingSearch.whileSearching]), which its end takes to call
     * [searchEnded]: an end before the write reads as no search; one after it finds SEARCHING, and
     * [searchEnded] makes it IDLE. Lock order: the search's, then [current]'s, whose update calls no
     * collector.
     */
    private fun endStage(
        listener: SubmitListener,
        write: PairingState.(PairingStage) -> PairingState,
    ) {
        search.whileSearching { searching ->
            val stage = if (searching) PairingStage.SEARCHING else PairingStage.IDLE
            beforeStageWrite()
            val now = current.updateAndGet { it.write(stage) }
            if (searching) listener.failed(now.problem)
        }
    }
}

@Suppress("TooGenericExceptionCaught") // The adb client and the system may throw anything; the step must not hang.
private suspend fun tried(
    client: PairingClient,
    search: PairingSearch,
    code: PairingDigits,
    port: Int?,
): PairingProblem? =
    try {
        attempt(client, search, code, port)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unforeseen: Exception) {
        // Only the class: a message may name the port or the device.
        Log.w(TAG, "pairing failed: ${unforeseen.javaClass.name}")
        PairingProblem.ERROR
    }

private suspend fun attempt(
    client: PairingClient,
    search: PairingSearch,
    code: PairingDigits,
    port: Int?,
): PairingProblem? {
    val at =
        if (port == null) {
            search.port()
        } else {
            search.extend()
            port
        }
    return if (at == null) PairingProblem.NO_SERVICE else problemOf(client.pair(at, code))
}

/** What [outcome] tells the user, `null` for none: it paired. */
internal fun problemOf(outcome: PairingOutcome): PairingProblem? =
    when (outcome) {
        PairingOutcome.PAIRED -> null
        PairingOutcome.UNREACHABLE -> PairingProblem.UNREACHABLE
        PairingOutcome.REJECTED -> PairingProblem.REJECTED
        PairingOutcome.WRONG_CODE -> PairingProblem.WRONG_CODE
        PairingOutcome.TIMEOUT -> PairingProblem.TIMEOUT
        PairingOutcome.TLS, PairingOutcome.PROTOCOL -> PairingProblem.ERROR
        PairingOutcome.KEY_STORE_FAILED -> PairingProblem.KEY_STORE_FAILED
    }

private const val TAG = "PhoneAgentSetup"

/** Hears nothing: a submit from the app, whose page shows how it ended. */
private val SILENT = object : SubmitListener {}
