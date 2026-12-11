package dev.phoneagent.app.model.settings

import dev.phoneagent.app.model.writeAtomically
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/**
 * [ModelSettings] in [location], replaced atomically ([writeAtomically]). Loading validates
 * everything ([ModelSettings.problem]) and never reads a broken file as empty settings.
 *
 * [location] is resolved on the first load, save or reset, not when this is made: making one does
 * no disk I/O. Those three block; callers run them on a background thread.
 */
internal class ModelSettingsFile(
    private val location: Lazy<File>,
) {
    /** The settings in [file], which is already known. */
    constructor(file: File) : this(lazyOf(file))

    private val file: File get() = location.value

    /**
     * The settings on disk. Only a file that is not there is [SettingsLoad.Empty]; one that is there
     * but cannot be read (no permission, a directory in its place, a failed read) is broken, so
     * nothing it may reference is deleted. Which one it is comes from the open itself, one system
     * call: `java.io` reports all of them as `FileNotFoundException`, and checking `exists()` first
     * would leave a window between the check and the read.
     */
    fun load(): SettingsLoad =
        try {
            parse(String(Files.readAllBytes(file.toPath()), Charsets.UTF_8))
        } catch (ignoredNoFile: NoSuchFileException) {
            // The open found no file: first run, or after a reset.
            SettingsLoad.Empty
        } catch (ignoredUnreadable: IOException) {
            // It is there but cannot be read. Named by kind only; the path is the app's own.
            SettingsLoad.Broken(SettingsProblem(SettingsProblemKind.UNREADABLE_FILE, null))
        }

    /**
     * Replaces the file with [settings]; throws [IOException] when it cannot be written (the old
     * file stays) and [IllegalArgumentException] for settings that would not load.
     */
    fun save(settings: ModelSettings) {
        val problem = settings.problem()
        require(problem == null) { "settings would not load: ${problem?.kind} at ${problem?.where}" }
        writeAtomically(file, encode(settings).toByteArray(Charsets.UTF_8))
    }

    /** Deletes the file: the next load is [SettingsLoad.Empty]. [IOException] when it cannot, and the file stays. */
    fun reset() {
        Files.deleteIfExists(file.toPath())
    }

    companion object {
        /** Its name in `filesDir`. */
        const val NAME: String = "model-settings.json"

        private val JSON = Json { encodeDefaults = true }

        /** [settings] as [save] writes them: equal settings, equal text. */
        fun encode(settings: ModelSettings): String = JSON.encodeToString(serializer<ModelSettings>(), settings)

        /**
         * [text] as settings. Decoding errors keep only their JSON path and offset: kotlinx quotes the
         * input in its messages, and validation messages are not shown at all.
         */
        fun parse(text: String): SettingsLoad =
            try {
                checked(JSON.decodeFromString(serializer<ModelSettings>(), text))
            } catch (e: SerializationException) {
                // Not JSON, not the settings' shape, or (wrapped, with its path) a value's own validation.
                SettingsLoad.Broken(SettingsProblem(kindOf(e), locate(e.message)))
            } catch (ignoredInvalid: IllegalArgumentException) {
                // A value's own validation (profile, ids, capabilities) refused it while decoding.
                SettingsLoad.Broken(SettingsProblem(SettingsProblemKind.INVALID_VALUE, null))
            }

        private fun checked(settings: ModelSettings): SettingsLoad =
            settings.problem()?.let { SettingsLoad.Broken(it) } ?: SettingsLoad.Loaded(settings)

        /** A value that refused itself (a profile, an id) arrives wrapped, with the path where it was decoded. */
        private fun kindOf(e: SerializationException): SettingsProblemKind {
            val cause = e.cause
            return if (cause is IllegalArgumentException && cause !is SerializationException) {
                SettingsProblemKind.INVALID_VALUE
            } else {
                SettingsProblemKind.MALFORMED
            }
        }

        /** `$.path` and `offset N` from a kotlinx message, without the input it quotes. */
        fun locate(message: String?): String? {
            val text = message.orEmpty()
            val parts =
                listOfNotNull(
                    PATH.find(text)?.groupValues?.get(1),
                    OFFSET
                        .find(text)
                        ?.groupValues
                        ?.get(1)
                        ?.let { "offset $it" },
                )
            return parts.joinToString(", ").ifEmpty { null }
        }

        /** The path after `$`: letters, marks, digits and `_` of any script, `.`, `[`, `]`, on every platform. */
        private val PATH = Regex("""at path:? (\$[\p{L}\p{M}\p{N}\p{Pc}.\[\]]*)""")

        /** The offset, in ASCII digits as kotlinx writes it. */
        private val OFFSET = Regex("""offset ([0-9]+)""")
    }
}

/** What [ModelSettingsFile.load] found. */
internal sealed interface SettingsLoad {
    /** No settings yet. */
    data object Empty : SettingsLoad

    /** Valid settings. */
    data class Loaded(
        val settings: ModelSettings,
    ) : SettingsLoad

    /** Settings that cannot be used; the UI offers a reset and changes nothing else. */
    data class Broken(
        val problem: SettingsProblem,
    ) : SettingsLoad
}
