package dev.phoneagent.app.server

import dev.phoneagent.app.model.writeAtomically
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/**
 * Whether the user on the phone paused the computer ([ToolServerHub.pause]), kept across the app's
 * process: `noBackupFilesDir/toolserver/pause.json`, `{"version":1,"paused":true}` or `false`.
 *
 * - [write] replaces the file atomically ([writeAtomically]), a pause and an allow alike; a write
 *   that fails throws [IOException] and leaves the file as it was, or replaced but not known to
 *   outlast a loss of power.
 * - [read]: no file is no pause; a file of [PAUSE_FORMAT_VERSION] says what it holds; any other
 *   file (one that cannot be read, is not JSON, lacks a field or says one twice, or is of a
 *   version this app does not read) is read as paused ([RecordedPause.Unreadable]): whether the user paused cannot be
 *   told, and a pause wrongly kept costs a tap on Allow again, a pause wrongly dropped hands the
 *   phone back to the computer unseen.
 * - [PAUSE_FORMAT_VERSION] is the file's format: a change of its fields means a new version, and
 *   a function in [read] that migrates the files of the older one.
 *
 * Its IO is done on the calling thread, one call at a time. Making it does no disk I/O, so it may
 * be made on the main thread: [noBackupDir] is resolved by the first call. Open for tests, which
 * fail or hold its writes.
 */
internal open class PauseRecord(
    noBackupDir: Lazy<File>,
) {
    /** A record in a directory that is already known. */
    constructor(noBackupDir: File) : this(lazyOf(noBackupDir))

    private val file by lazy { File(noBackupDir.value, PAUSE_PATH) }

    /** What the file says. */
    @Synchronized
    open fun read(): RecordedPause =
        when (val text = text()) {
            // Never saved: the user never paused the computer since the app's data was made.
            null -> RecordedPause.Recorded(false)

            else -> text.fold(::decoded) { RecordedPause.Unreadable(it.javaClass.name) }
        }

    /** Saves [paused], or throws the [IOException] the write failed with ([writeAtomically]). */
    @Synchronized
    open fun write(paused: Boolean) {
        val fields = mapOf(VERSION_FIELD to JsonPrimitive(PAUSE_FORMAT_VERSION), PAUSED_FIELD to JsonPrimitive(paused))
        val text = Json.encodeToString(serializer<JsonObject>(), JsonObject(fields))
        writeAtomically(file, text.toByteArray(Charsets.UTF_8))
    }

    /**
     * The file's text; `null` when there is no file, a failure when it is there but cannot be read
     * (a directory in its place, say): which one comes from the open itself.
     */
    private fun text(): Result<String>? =
        try {
            Result.success(String(Files.readAllBytes(file.toPath()), Charsets.UTF_8))
        } catch (ignoredNoFile: NoSuchFileException) {
            // The open found no file.
            null
        } catch (e: IOException) {
            // It is there but cannot be read.
            Result.failure(e)
        }
}

/** What [PauseRecord.read] found. */
internal sealed interface RecordedPause {
    /** Whether the computer is to be paused as the process starts. */
    val paused: Boolean

    /** A file of this version, or none ([paused] `false`). */
    data class Recorded(
        override val paused: Boolean,
    ) : RecordedPause

    /** A file that cannot be told, read as paused; [reason] names why (a class name, no path). */
    data class Unreadable(
        val reason: String,
    ) : RecordedPause {
        override val paused: Boolean get() = true
    }
}

/** What a file of [text] says ([fromFields]); unreadable when it is not a JSON object, told by the class of why. */
private fun decoded(text: String): RecordedPause =
    try {
        fromFields(Json.decodeFromString(serializer<JsonObject>(), text), text)
    } catch (e: IllegalArgumentException) {
        // Not a JSON object (SerializationException is one).
        RecordedPause.Unreadable(e.javaClass.name)
    }

/**
 * What a file of [text] with [fields] says: those of [PAUSE_FORMAT_VERSION] and none more, each
 * once, as [PauseRecord.write] spells them (spaces and their order aside): the version `1`, not
 * `1e0` or `01`, the pause `true` or `false`, not `False` or a string; anything else unreadable.
 */
private fun fromFields(
    fields: JsonObject,
    text: String,
): RecordedPause {
    val paused = fields.literal(PAUSED_FIELD)?.toBooleanStrictOrNull()
    return when {
        fields.literal(VERSION_FIELD) != PAUSE_FORMAT_VERSION.toString() -> RecordedPause.Unreadable(VERSION_FIELD)

        paused == null || fields.keys != V1_FIELDS -> RecordedPause.Unreadable(PAUSED_FIELD)

        // The fields keep the last of a name said twice only: written again, they are not the file.
        fields.toString() != text.filterNot(Char::isWhitespace) -> RecordedPause.Unreadable(SAID_TWICE)

        else -> RecordedPause.Recorded(paused)
    }
}

/** A field of this object as the file spells it, when it is a number or `true` or `false`; `null` for a string. */
private fun JsonObject.literal(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.content

/** The version of the file [PauseRecord] writes, and the only one it reads. */
internal const val PAUSE_FORMAT_VERSION: Int = 1

private const val VERSION_FIELD = "version"
private const val PAUSED_FIELD = "paused"

/** Why a file whose fields are not each there once, spelt as written, is unreadable. */
private const val SAID_TWICE = "repeated"

/** The fields of a file of version 1: they are the format. */
private val V1_FIELDS = setOf(VERSION_FIELD, PAUSED_FIELD)
private const val PAUSE_PATH = "toolserver/pause.json"
