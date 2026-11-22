package dev.phoneagent.app.debug

import android.content.Context
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.agent.RetryInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.ConcurrentHashMap

/**
 * How many times the app's tasks retry a failed request, as the debug model configuration saved it
 * with the settings of its last request ([DebugModelRequest.retries]), in [file]; without the file
 * they retry as the product does. Only in debug builds.
 *
 * The settings and the count are one generation. A debug request replaces both under the lock of
 * [file] ([replace]), shared by every instance on it, and a task takes both under it ([withCount]):
 * a task started while a request runs waits for it, and never pairs the settings of one request
 * with the count of another. The debug entry and the tasks run in the app's one process, so the
 * lock is a process's. While a request runs the file holds a mark instead of a count, and the
 * request ends by writing the count that goes with the settings it left. One that cannot (a write
 * refused, the process gone, a count before it that could not be read) leaves the mark ([marked]):
 * no task starts until a request saves, or a reset ends.
 *
 * @param io where the file is read and written.
 */
internal class DebugRetries(
    private val file: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = LOCKS.computeIfAbsent(file.absolutePath) { Mutex() }

    /**
     * What a task starts with: [models] (what it reads of the saved settings) and the saved count
     * ([read]), with no debug request running. Throws what [read] throws.
     */
    suspend fun <T> withCount(models: suspend () -> T): Pair<T, Int?> =
        lock.withLock { models() to withContext(io) { read() } }

    /**
     * Runs [change], a debug request that may replace the settings (deleting them first when
     * [reset]), and leaves the count that goes with what it left: [retries] when it saved, none after
     * a [reset] that did not (the settings the count went with are gone), else the count from before.
     * When that count cannot be read (the mark, a broken file) a request that saves nothing leaves
     * the mark. Whatever [change] throws propagates and leaves the mark too.
     */
    suspend fun replace(
        reset: Boolean,
        retries: Int?,
        change: suspend () -> SetupOutcome,
    ): SetupOutcome =
        lock.withLock {
            val before = if (reset) Leave.Count(null) else withContext(io) { before() }
            withContext(io) { writeAtomically(file, MARK.toByteArray(Charsets.UTF_8)) }
            val outcome = change()
            val after = if (outcome is SetupOutcome.Saved) Leave.Count(retries) else before
            if (after is Leave.Count) withContext(io) { write(after.count) }
            outcome
        }

    /** The count to put back if the request saves nothing; the mark when it cannot be read. */
    private fun before(): Leave =
        try {
            Leave.Count(read())
        } catch (ignoredUnreadable: IOException) {
            // It cannot be put back: tasks refused it already, and keep refusing.
            Leave.Mark
        } catch (ignoredNoCount: IllegalStateException) {
            // The mark, or a file only a failed write can have left: the same.
            Leave.Mark
        }

    /**
     * The saved count, `null` when none is saved: only when the file is not there. One that is there
     * but cannot be read (no permission, a directory in its place) is an [IOException], so a task
     * does not start rather than retry as the product does; one that holds the mark, or anything but
     * a count in [DEBUG_RETRIES], is an [IllegalStateException]. Which one it is comes from the open
     * itself: `java.io` reports all of them as `FileNotFoundException`.
     */
    fun read(): Int? {
        val text =
            try {
                String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
            } catch (ignoredAbsent: NoSuchFileException) {
                // Nothing saved: the product's default.
                return null
            }
        check(text != MARK) { "a debug model request did not save its retries; send one that does" }
        return text.toIntOrNull()?.takeIf { it in DEBUG_RETRIES }
            ?: error("${file.name} holds no retry count in $DEBUG_RETRIES")
    }

    /** Whether the file holds the mark, so no task starts; `false` when it cannot be read. */
    fun marked(): Boolean =
        try {
            String(Files.readAllBytes(file.toPath()), Charsets.UTF_8) == MARK
        } catch (ignoredUnreadable: IOException) {
            // Not there, or not readable: either way not the mark ([read] tells tasks which).
            false
        }

    /**
     * Saves [retries] (in [DEBUG_RETRIES]), or deletes the saved count when `null`; [IOException]
     * when it cannot, a delete refused included.
     */
    fun write(retries: Int?) {
        if (retries == null) {
            Files.deleteIfExists(file.toPath())
            return
        }
        require(retries in DEBUG_RETRIES) { "retries must be in $DEBUG_RETRIES, got $retries" }
        writeAtomically(file, retries.toString().toByteArray(Charsets.UTF_8))
    }

    /** What a request leaves in the file: a [Count] (`null`: none), or the [Mark]. */
    private sealed interface Leave {
        data class Count(
            val count: Int?,
        ) : Leave

        data object Mark : Leave
    }

    companion object {
        /** The app's saved count, in `noBackupFilesDir`. */
        fun of(context: Context): DebugRetries = DebugRetries(File(context.applicationContext.noBackupFilesDir, PATH))

        private const val PATH = "debug/retries"
    }
}

/** What the file holds while a request runs, and after one that could not write its count. */
private const val MARK = "replacing"

/** The lock of each file, by its absolute path. */
private val LOCKS = ConcurrentHashMap<String, Mutex>()

/** The counts a debug request may set: none up to the product's default, never more. */
internal val DEBUG_RETRIES: IntRange = 0..RetryInterceptor.DEFAULT_MAX_RETRIES
