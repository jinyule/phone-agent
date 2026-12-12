package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.PortMapping
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * What a batch on the device [serial] changes, as it found it, kept in [dir] before the first change
 * ([keep]) and dropped once its teardown put everything back ([drop]): the settings, and the port
 * mappings it makes, each kept before it is made. A batch whose teardown never ran (the JVM killed,
 * the computer off) or left problems leaves it, and the next batch on that device puts it back
 * before anything else ([left]). One file per device, named by its serial (a character a file name
 * cannot hold is `_`), which the file also holds.
 */
internal class BatchJournal(
    dir: Path,
    val serial: String,
) {
    private val file = dir.resolve("$PREFIX${serial.map { if (it in FILE_SAFE) it else '_' }.joinToString("")}.json")

    /**
     * What the last batch on [serial] changed and did not put back, or `null` when it left nothing.
     * A file that is not what [keep] writes, or that names another device, is a [HarnessException]:
     * the batch must not start over it.
     */
    fun left(): Left? {
        val text =
            try {
                Files.readString(file)
            } catch (ignoredNone: NoSuchFileException) {
                // No batch on this device left anything.
                return null
            } catch (unreadable: IOException) {
                // The file is there but cannot be read: what it holds is not known.
                throw HarnessException("cannot read $file: ${unreadable.message}", unreadable)
            }
        val kept = decoded(text)
        if (kept.format != FORMAT || kept.serial != serial) {
            throw HarnessException("$file is not what a batch on $serial keeps")
        }
        return Left(
            kept.settings.associate { SettingKey(it.ns, it.key) to it.value },
            kept.mappings.map { PortMapping(it.direction, it.port) },
        )
    }

    /**
     * Keeps [settings], each as the batch found it (`null` for unset), and the port [mappings] it
     * makes, replacing what was kept.
     */
    fun keep(
        settings: Map<SettingKey, String?>,
        mappings: List<PortMapping> = emptyList(),
    ) {
        val kept =
            Kept(
                FORMAT,
                serial,
                settings.map { (key, value) -> KeptSetting(key.ns, key.key, value) },
                mappings.map { KeptMapping(it.direction, it.port) },
            )
        val temp = file.resolveSibling("${file.fileName}.tmp")
        try {
            Files.createDirectories(file.parent)
            Files.writeString(temp, WIRE.encodeToString(Kept.serializer(), kept) + "\n")
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (failed: IOException) {
            // Without the file a batch killed later could not be put back: no change may start.
            throw HarnessException("cannot keep what the batch changes in $file: ${failed.message}", failed)
        }
    }

    /** Drops what was kept, once it is all put back. */
    fun drop() {
        try {
            Files.deleteIfExists(file)
        } catch (failed: IOException) {
            // The next batch puts back the same values again, which changes nothing.
            throw HarnessException("cannot delete $file: ${failed.message}", failed)
        }
    }

    private fun decoded(text: String): Kept =
        try {
            WIRE.decodeFromString(Kept.serializer(), text)
        } catch (malformed: SerializationException) {
            // Not a file this harness wrote, or cut short.
            throw HarnessException("$file is not what a batch on $serial keeps: ${malformed.message}", malformed)
        } catch (malformed: IllegalArgumentException) {
            // As above: kotlinx reports some malformed input as this.
            throw HarnessException("$file is not what a batch on $serial keeps: ${malformed.message}", malformed)
        }
}

/**
 * Where batches keep what they change ([BatchJournal]), the same for every checkout, so that a clean
 * build or another checkout of the harness still finds what a batch left: `phoneagent-eval` under
 * [env]'s `XDG_STATE_HOME`, or under `.local/state` in [home] when that is unset, empty or not an
 * absolute path (which the XDG base directory spec says to ignore).
 */
internal fun journalDir(
    env: Map<String, String>,
    home: Path,
): Path {
    val state = env[STATE_HOME]?.takeIf { it.isNotEmpty() }?.let { Path.of(it) }?.takeIf { it.isAbsolute }
    return (state ?: home.resolve(".local").resolve("state")).resolve(JOURNAL_DIR)
}

/** What a batch left: each setting as it found it ([settings], `null` for unset), and the port [mappings] it made. */
internal data class Left(
    val settings: Map<SettingKey, String?>,
    val mappings: List<PortMapping>,
)

@Serializable
private data class Kept(
    val format: Int,
    val serial: String,
    val settings: List<KeptSetting>,
    val mappings: List<KeptMapping>,
)

@Serializable
private data class KeptMapping(
    val direction: PortMapping.Direction,
    val port: Int,
)

@Serializable
private data class KeptSetting(
    val ns: Namespace,
    val key: String,
    val value: String?,
)

private val WIRE = Json { explicitNulls = true }
private const val FORMAT = 2
private const val PREFIX = "pending-teardown-"
private const val STATE_HOME = "XDG_STATE_HOME"
private const val JOURNAL_DIR = "phoneagent-eval"
private val FILE_SAFE = ('A'..'Z').toSet() + ('a'..'z') + ('0'..'9') + setOf('.', '-')
