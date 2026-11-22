package dev.phoneagent.app.debug

import android.content.Context
import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.agent.RetryInterceptor
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/**
 * How many times the app's tasks retry a failed request, as the debug model configuration saved it
 * with the settings of its last request ([DebugModelRequest.retries]), in [file]. Every task the
 * app starts after that reads it (`retryOverride`); without the file they retry as the product
 * does. Only in debug builds.
 */
internal class DebugRetries(
    private val file: File,
) {
    /**
     * The saved count, `null` when none is saved: only when the file is not there. One that is there
     * but cannot be read (no permission, a directory in its place) is an [IOException], so a task
     * does not start rather than retry as the product does; one that holds anything but a count in
     * [DEBUG_RETRIES] is an [IllegalStateException]: only [write] writes it. Which one it is comes
     * from the open itself: `java.io` reports all of them as `FileNotFoundException`.
     */
    fun read(): Int? {
        val text =
            try {
                String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
            } catch (ignoredAbsent: NoSuchFileException) {
                // Nothing saved: the product's default.
                return null
            }
        return text.toIntOrNull()?.takeIf { it in DEBUG_RETRIES }
            ?: error("${file.name} holds no retry count in $DEBUG_RETRIES")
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

    companion object {
        /** The app's saved count, in `noBackupFilesDir`. */
        fun of(context: Context): DebugRetries = DebugRetries(File(context.applicationContext.noBackupFilesDir, PATH))

        private const val PATH = "debug/retries"
    }
}

/** The counts a debug request may set: none up to the product's default, never more. */
internal val DEBUG_RETRIES: IntRange = 0..RetryInterceptor.DEFAULT_MAX_RETRIES
