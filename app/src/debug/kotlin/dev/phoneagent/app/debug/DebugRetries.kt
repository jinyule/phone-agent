package dev.phoneagent.app.debug

import android.content.Context
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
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
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * How many times the app's tasks retry a failed request, as the debug model configuration saved it
 * with the settings of its last request ([DebugModelRequest.retries]), in [file]; without the file
 * they retry as the product does. Only in debug builds.
 *
 * The settings and the count are one generation. The file holds the count with the settings it was
 * saved with ([SavedCount.settings], [fingerprintOf] them), and a task takes the count only with
 * those very settings: once anything else saved other settings (the settings screen, which knows
 * nothing of this file), its tasks retry as the product does. A debug request replaces the
 * settings and the count under the lock of [file] ([replace]), shared by every instance on it, and
 * a task takes both under it ([withCount]): a task started while a request runs waits for it. The
 * debug entry and the tasks run in the app's one process, so the lock is a process's. While a
 * request runs the file holds a mark instead of a count, and the request ends by writing the count
 * that goes with the settings it left. One that cannot (a write refused, the process gone, a count
 * before it that could not be read) leaves the mark ([marked]): no task starts until a request
 * saves, or a reset ends.
 *
 * @param io where the file is read and written.
 */
internal class DebugRetries(
    private val file: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = LOCKS.computeIfAbsent(file.absolutePath) { Mutex() }

    /**
     * What a task starts with: [models] (what it reads of the saved settings, which are [settingsOf]
     * them) and the saved count ([read]) when it was saved with those settings, else `null`; with no
     * debug request running. Throws what [read] throws.
     */
    suspend fun <T> withCount(
        models: suspend () -> T,
        settingsOf: (T) -> ModelSettings,
    ): Pair<T, Int?> =
        lock.withLock {
            val taken = models()
            val saved = withContext(io) { read() }
            taken to saved?.takeIf { it.settings == fingerprintOf(settingsOf(taken)) }?.count
        }

    /**
     * Runs [change], a debug request that may replace the settings (deleting them first when
     * [reset]), and leaves the count that goes with what it left: [retries] with the settings it
     * saved, when it saved; none after a [reset] that did not (the settings the count went with are
     * gone); else the count from before, with the settings it went with. When that count cannot be
     * read (the mark, a broken file) a request that saves nothing leaves the mark. Whatever [change]
     * throws propagates and leaves the mark too.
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
            val after =
                if (outcome is SetupOutcome.Saved) {
                    Leave.Count(retries?.let { SavedCount(it, fingerprintOf(outcome.settings)) })
                } else {
                    before
                }
            if (after is Leave.Count) withContext(io) { write(after.saved) }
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
     * The saved count with its settings, `null` when none is saved: only when the file is not there.
     * One that is there but cannot be read (no permission, a directory in its place) is an
     * [IOException], so a task does not start rather than retry as the product does; one that holds
     * the mark, or anything but a count in [DEBUG_RETRIES] and the settings' fingerprint, is an
     * [IllegalStateException]. Which one it is comes from the open itself: `java.io` reports all of
     * them as `FileNotFoundException`.
     */
    fun read(): SavedCount? {
        val text =
            try {
                String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
            } catch (ignoredAbsent: NoSuchFileException) {
                // Nothing saved: the product's default.
                return null
            }
        check(text != MARK) { "a debug model request did not save its retries; send one that does" }
        val (written, settings) = text.split(" ").takeIf { it.size == 2 } ?: noCount()
        val count = written.toIntOrNull()?.takeIf { "$it" == written && it in DEBUG_RETRIES } ?: noCount()
        if (!FINGERPRINT.matches(settings)) noCount()
        return SavedCount(count, settings)
    }

    private fun noCount(): Nothing = error("${file.name} holds no retry count in $DEBUG_RETRIES")

    /** Whether the file holds the mark, so no task starts; `false` when it cannot be read. */
    fun marked(): Boolean =
        try {
            String(Files.readAllBytes(file.toPath()), Charsets.UTF_8) == MARK
        } catch (ignoredUnreadable: IOException) {
            // Not there, or not readable: either way not the mark ([read] tells tasks which).
            false
        }

    /**
     * Saves [saved], or deletes the saved count when `null`; [IOException] when it cannot, a delete
     * refused included.
     */
    fun write(saved: SavedCount?) {
        if (saved == null) {
            Files.deleteIfExists(file.toPath())
            return
        }
        writeAtomically(file, "${saved.count} ${saved.settings}".toByteArray(Charsets.UTF_8))
    }

    /** What a request leaves in the file: a [Count] (`null`: none), or the [Mark]. */
    private sealed interface Leave {
        data class Count(
            val saved: SavedCount?,
        ) : Leave

        data object Mark : Leave
    }

    companion object {
        /** The app's saved count, in `noBackupFilesDir`. */
        fun of(context: Context): DebugRetries = DebugRetries(File(context.applicationContext.noBackupFilesDir, PATH))

        private const val PATH = "debug/retries"
    }
}

/**
 * A saved retry [count] (in [DEBUG_RETRIES]) and the [settings] it was saved with, as their
 * [fingerprintOf].
 */
internal data class SavedCount(
    val count: Int,
    val settings: String,
) {
    init {
        require(count in DEBUG_RETRIES) { "retries must be in $DEBUG_RETRIES, got $count" }
        require(FINGERPRINT.matches(settings)) { "settings are a fingerprint of 64 hex digits" }
    }
}

/**
 * The fingerprint of [settings]: the SHA-256 of their whole text as saved ([ModelSettingsFile.encode]),
 * so settings that differ in anything (a model, an address, a header) differ in it.
 */
internal fun fingerprintOf(settings: ModelSettings): String {
    val text = ModelSettingsFile.encode(settings).toByteArray(Charsets.UTF_8)
    val digest = MessageDigest.getInstance("SHA-256").digest(text)
    return BigInteger(1, digest).toString(HEX).padStart(FINGERPRINT_DIGITS, '0')
}

/** What the file holds while a request runs, and after one that could not write its count. */
private const val MARK = "replacing"

private const val HEX = 16
private const val FINGERPRINT_DIGITS = 64
private val FINGERPRINT = Regex("[0-9a-f]{64}")

/** The lock of each file, by its absolute path. */
private val LOCKS = ConcurrentHashMap<String, Mutex>()

/** The counts a debug request may set: none up to the product's default, never more. */
internal val DEBUG_RETRIES: IntRange = 0..RetryInterceptor.DEFAULT_MAX_RETRIES
