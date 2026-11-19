package dev.phoneagent.app.setup

import android.Manifest
import android.util.Log
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where the grant of WRITE_SECURE_SETTINGS stands for one helper. */
internal enum class GrantStage {
    /** Asked; the helper has not answered yet. */
    GRANTING,

    /** The helper granted it, and read it back. */
    GRANTED,

    /** The helper could not grant it, or not confirm it (a ROM that blocks `pm grant`). */
    FAILED,

    /** The helper may not grant it: our own bug, as it is the one permission it may. */
    NOT_ALLOWED,

    /** No answer: the helper went away, or threw. */
    NO_ANSWER,
}

/** The grant asked of the helper [pid]. */
internal data class GrantMark(
    val pid: Int,
    val stage: GrantStage,
)

/**
 * The automatic steps as they stand (design §2.5): whether the user [agreed] to them, and the
 * [grant] asked of the last helper, `null` before any.
 */
internal data class AutoSetupState(
    val agreed: Boolean,
    val grant: GrantMark? = null,
)

/** Whether the user agreed to the automatic steps; kept across processes. */
internal interface AgreementNote {
    fun read(): Boolean

    /** The user agreed. */
    fun write()
}

/**
 * The automatic steps the user agreed to (design §2.3 step 5): once they did, each helper that
 * connects is asked once to grant this app WRITE_SECURE_SETTINGS, unless the app [held] it already.
 * Asked when [start]ed, when the helper connects and when the user [agree]s; never before they
 * agreed. A helper is told by its pid, which only memory keeps: a new process asks again, and a
 * helper whose grant failed is not asked again until [reprobe]. Each of those runs in [scope],
 * which must allow blocking: the grant is a Binder call, as are [held] and [grantOf]'s. Each
 * returns that work, which ends once the helper was asked, or there was nothing to ask.
 *
 * [state]'s first read reads [note].
 */
internal class AutoSetup(
    private val note: AgreementNote,
    private val helper: Lazy<HelperLauncher.Helper>,
    private val held: () -> Boolean,
    private val grantOf: (HelperState.Connected) -> SelfGrant,
    private val scope: CoroutineScope,
) {
    private val current: MutableStateFlow<AutoSetupState> by lazy { MutableStateFlow(AutoSetupState(note.read())) }

    /** Guards the step from [state]'s grant to a new one. */
    private val lock = Any()

    /** Where the automatic steps stand. */
    val state: StateFlow<AutoSetupState> get() = current

    /** Watches the helper from now on, and asks the one connected now. */
    fun start(): Job =
        scope.launch {
            // Only what is current when it runs: a change delivered late asks no helper that went away.
            helper.value.addListener { scope.launch { ask() } }
            ask()
        }

    /** The user agreed: from now on, and for the helper connected now. */
    fun agree(): Job =
        scope.launch {
            note.write()
            current.update { it.copy(agreed = true) }
            ask()
        }

    /**
     * Asks the helper connected now again, also one that was asked already. One that is still
     * answering is not asked a second time.
     */
    fun reprobe(): Job =
        scope.launch {
            synchronized(lock) {
                current.update { now -> if (now.grant?.stage == GrantStage.GRANTING) now else now.copy(grant = null) }
            }
            ask()
        }

    private fun ask() {
        val connected = helper.value.state as? HelperState.Connected ?: return
        val asked =
            synchronized(lock) {
                val now = current.value
                if (!now.agreed || now.grant?.pid == connected.pid || held()) return
                GrantMark(connected.pid, GrantStage.GRANTING).also { mark -> current.value = now.copy(grant = mark) }
            }
        var stage = GrantStage.NO_ANSWER
        try {
            stage = stageOf(grantOf(connected).grantSelf(Manifest.permission.WRITE_SECURE_SETTINGS))
        } catch (gone: HelperCallException) {
            // Its message may hold what the helper threw: only the class of the cause.
            Log.w(TAG, "helper ${connected.pid} did not answer the grant: ${gone.cause?.javaClass?.name}")
        } finally {
            // Also when the call failed otherwise: nothing stays asked for good.
            synchronized(lock) {
                current.update { if (it.grant === asked) it.copy(grant = GrantMark(asked.pid, stage)) else it }
            }
        }
    }

    private fun stageOf(result: Int): GrantStage =
        when (result) {
            GrantResult.GRANTED -> {
                GrantStage.GRANTED
            }

            GrantResult.NOT_ALLOWED -> {
                GrantStage.NOT_ALLOWED
            }

            GrantResult.FAILED -> {
                GrantStage.FAILED
            }

            else -> {
                Log.w(TAG, "the helper answered the grant with $result, which this release does not know")
                GrantStage.FAILED
            }
        }
}

private const val TAG = "PhoneAgentSetup"
