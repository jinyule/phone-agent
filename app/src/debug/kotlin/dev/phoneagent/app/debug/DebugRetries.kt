package dev.phoneagent.app.debug

import android.content.Context
import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.agent.RetryInterceptor
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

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
     * The saved count, `null` when none is saved. A file that holds anything but a count in
     * [DEBUG_RETRIES] is an [IllegalStateException]: only [write] writes it.
     */
    fun read(): Int? {
        val text =
            try {
                file.readText()
            } catch (ignoredAbsent: FileNotFoundException) {
                // Nothing saved: the product's default.
                return null
            }
        return text.toIntOrNull()?.takeIf { it in DEBUG_RETRIES }
            ?: error("${file.name} holds no retry count in $DEBUG_RETRIES")
    }

    /** Saves [retries] (in [DEBUG_RETRIES]), or deletes the saved count when `null`; [IOException] when it cannot. */
    fun write(retries: Int?) {
        if (retries == null) {
            if (file.exists() && !file.delete()) throw IOException("cannot delete ${file.name}")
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
