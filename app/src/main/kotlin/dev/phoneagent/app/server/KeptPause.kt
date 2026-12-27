package dev.phoneagent.app.server

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * The user's pause of the computer ([ToolServerHub.pause]), kept across the app's process in
 * [record]: the [latest] tasks it goes to, and what they say saved.
 *
 * - Each change is saved once it holds in memory (a pause asked for, gone through or cancelled, an
 *   allow, a start): in a scope of the process's own on [io], never cancelled, so a pause or an
 *   allow given while the server's service is gone is saved too. Each save writes the pause as it
 *   stands then, when it differs from what the record holds, so the latest state is written last
 *   whatever the order of the saves. Until a save is done, the record holds the state before: the
 *   process gone meanwhile, the next one begins as that.
 * - A write that fails, whatever it throws, leaves the pause as it is in memory, never let go for
 *   it, and is told ([unsaved], logged by its class alone) until the record holds the pause: tried
 *   again after a wait ([RETRIES], the last over and over, one at a time), at the next change, a
 *   start included, and at the next [load]. Each try writes the pause as it stands then. Should
 *   the process go before one succeeds, the next begins as the record says.
 * - [load] reads the record once, before the process's first start, which begins paused when it
 *   says so ([LatestTasks.loaded]) or cannot be read (logged by its reason alone).
 */
internal class KeptPause(
    private val record: PauseRecord,
    private val io: CoroutineDispatcher,
) {
    private val writes = CoroutineScope(SupervisorJob() + io + FAILURES)
    private val writeLock = Mutex()

    /**
     * What the record holds, as last read or written; `null` when not known: unreadable, a write
     * failed, or not read yet. Read and written under [writeLock] only.
     */
    private var written: Boolean? = null

    private val failed = MutableStateFlow(false)
    private val loadLock = Mutex()

    /** Whether the record was read ([load]); read and written under [loadLock] only. */
    private var read = false

    /** The computer's tasks of the server's latest start, which the user's pause goes to. */
    val latest: LatestTasks = LatestTasks { writes.launch { save() } }

    /**
     * Whether the user paused the computer and has not allowed it since: as the latest start's
     * tasks are, also while it closes, its port is taken or nothing serves it; before the
     * process's first start, as the record says ([load]). `null` until either is known.
     */
    val paused: StateFlow<Boolean?> get() = latest.paused

    /**
     * Whether the last save of the pause failed ([PauseRecord.write]), so the record may differ
     * from [paused]: until a save succeeds, or the pause is again as the record is read to be.
     */
    val unsaved: StateFlow<Boolean> = failed.asStateFlow()

    init {
        // The wait is given up as soon as the record holds the pause; the next failure begins with the shortest.
        writes.launch { failed.collectLatest { if (it) keepSaving() } }
    }

    /**
     * Reads the pause the user left when the process before went ([PauseRecord.read]), on [io],
     * once: again when a call was cancelled meanwhile. Later calls try a save that failed again,
     * without waiting for it.
     */
    suspend fun load() {
        loadLock.withLock {
            if (read) {
                writes.launch { save() }
                return@withLock
            }
            val found = writeLock.withLock { withContext(io) { record.read() }.also { written = it.recordedOrNull() } }
            if (found is RecordedPause.Unreadable) Log.w(TAG, "the pause cannot be read (${found.reason}); paused")
            latest.loaded(found.paused)
            read = true
        }
    }

    /**
     * Saves the pause as it stands now ([paused]), when it differs from what the record holds.
     * What a write throws but an [IOException] goes on to the caller, told as [unsaved] all the same.
     */
    private suspend fun save() {
        writeLock.withLock {
            val now = latest.paused.value ?: return@withLock
            try {
                if (now != written) {
                    // Not known what the record holds until the write returns.
                    written = null
                    if (record.saved(now)) written = now
                }
            } finally {
                failed.value = now != written
            }
        }
    }

    /** Saves the pause again after each of the [RETRIES], the last of them over and over, until cancelled. */
    private suspend fun keepSaving(): Nothing {
        var tries = 0
        while (true) {
            delay(RETRIES[tries.coerceAtMost(RETRIES.lastIndex)])
            tries++
            // On its own, so one that throws is logged and does not end the tries.
            writes.launch { save() }.join()
        }
    }
}

/** What the record holds as [this] read it, `null` when that cannot be told. */
private fun RecordedPause.recordedOrNull(): Boolean? = (this as? RecordedPause.Recorded)?.paused

/** Whether [paused] was written ([PauseRecord.write]); a failure is logged by its class alone. */
private fun PauseRecord.saved(paused: Boolean): Boolean {
    try {
        write(paused)
    } catch (failed: IOException) {
        // Kept in memory as it is: told on the computer page and by the notification, and tried again.
        Log.w(TAG, "cannot save the pause (${failed.javaClass.name})")
        return false
    }
    return true
}

private const val TAG = "PhoneAgentServer"

/** How long a save that failed waits for its next try, each time it fails again; the last from then on. */
private val RETRIES = listOf(1.seconds, 5.seconds, 30.seconds)

/** A save that failed past its own handling: logged by class only. */
private val FAILURES =
    CoroutineExceptionHandler {
        _,
        failure,
        ->
        Log.w(TAG, "saving the pause failed (${failure.javaClass.name})")
    }
