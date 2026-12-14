package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.PREPARED_SETTINGS
import dev.phoneagent.eval.device.PortMapping
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * What a batch on the device [serial] changes, as it found it, kept in [dir] before the first change
 * ([keep]) and dropped once its teardown put everything back ([drop]): the settings, and the port
 * mappings it makes, each kept before it is made. A batch whose teardown never ran (the JVM killed,
 * the computer off) or left problems leaves it, and the next batch on that device puts it back
 * before anything else ([left]). One file per device, named by its serial (a character a file name
 * cannot hold is `_`), which the file also holds. Each [keep] replaces the file whole, and its
 * contents and the rename reach the disk before it returns (on macOS, fsync reaches the drive, whose
 * own cache a power loss may still lose). A batch holds the device's [lock] while it reads, puts
 * back, keeps and drops the file, so that two batches on one device never run at once, from one
 * checkout or two.
 */
internal class BatchJournal(
    private val dir: Path,
    val serial: String,
    private val opens: (Path) -> FileChannel = ::lockChannel,
) {
    private val name = "$PREFIX${serial.map { if (it in FILE_SAFE) it else '_' }.joinToString("")}"

    /** The file what the batch changes is kept in. */
    val file: Path = dir.resolve("$name.json")

    /** The file whose lock a batch on [serial] holds ([lock]); it stays when the lock is released. */
    val lockFile: Path = dir.resolve("$name.lock")

    /**
     * Takes the lock of [lockFile], held until the result is closed; `null` when another batch holds
     * it, in this JVM or another. The lock is the system's: a process that ends, killed or not,
     * releases it, so what a killed batch left is still put back by the next. One this JVM holds is
     * refused by the file's real path ([HELD]) before any channel to it is opened: on some systems,
     * closing a second channel to a file releases every lock this JVM holds on it.
     */
    fun lock(): AutoCloseable? {
        val held =
            try {
                Files.createDirectories(dir)
                dir.toRealPath().resolve(lockFile.fileName)
            } catch (failed: IOException) {
                // Without the lock no batch may start: another may be running on the device.
                throw HarnessException("cannot open $lockFile: ${failed.message}", failed)
            }
        if (!HELD.add(held)) return null
        var taken: AutoCloseable? = null
        try {
            taken = lockedChannel()?.let { channel -> AutoCloseable { released(channel, held) } }
        } finally {
            if (taken == null) HELD.remove(held)
        }
        return taken
    }

    /** A channel to [lockFile] holding its lock, or `null` when another process holds it. */
    private fun lockedChannel(): FileChannel? {
        val channel =
            try {
                opens(lockFile)
            } catch (failed: IOException) {
                // Without the lock no batch may start: another may be running on the device.
                throw HarnessException("cannot open $lockFile: ${failed.message}", failed)
            }
        val lock = locked(channel)
        if (lock == null) channel.close()
        return lock?.let { channel }
    }

    /** The lock of [channel], or `null` when another batch holds it. */
    private fun locked(channel: FileChannel): FileLock? =
        try {
            channel.tryLock()
        } catch (ignoredHeld: OverlappingFileLockException) {
            // This JVM holds it by another path than [HELD] knows (a hard link): held all the same.
            null
        } catch (failed: IOException) {
            // Whether another batch holds it is not known.
            channel.close()
            throw HarnessException("cannot lock $lockFile: ${failed.message}", failed)
        }

    /**
     * What the last batch on [serial] changed and did not put back, or `null` when it left nothing.
     * A file that is not what [keep] writes, or that names another device, is a [HarnessException]:
     * the batch must not start over it. Its whole shape is checked here, before any of it is put back.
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
        unkept(text, kept)?.let { throw HarnessException("$file is not what a batch on $serial keeps: $it") }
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
            written(temp, WIRE.encodeToString(serializer<Kept>(), kept) + "\n")
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            synced(file.parent)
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

    /**
     * What makes [text], decoded as [kept], other than a file [keep] writes here, or `null`: another
     * device; a key repeated, out of its place or not the journal's (the text is not what [keep]
     * writes for [kept]); a setting or a mapping kept twice; more than one forward (a batch makes
     * one); a port no port can be; or settings other than those of a stage of the batch: the ones
     * the preparation changes, kept before it changes them, or those with the tracked settings'
     * baseline, kept before the first run.
     */
    private fun unkept(
        text: String,
        kept: Kept,
    ): String? {
        val keys = kept.settings.map { SettingKey(it.ns, it.key) }
        return when {
            kept.serial != serial -> "it is of the device ${kept.serial}"

            WIRE.encodeToString(serializer<Kept>(), kept) + "\n" != text -> "it is not written as a batch writes it"

            keys.toSet().size != keys.size -> "a setting is kept twice"

            keys.toSet() !in STAGES -> "its settings are not those of a stage of a batch"

            kept.mappings.toSet().size != kept.mappings.size -> "a port mapping is kept twice"

            kept.mappings.count {
                it.direction == PortMapping.Direction.FORWARD
            } > 1 -> "it keeps more than one forward"

            kept.mappings.any { it.port !in PORTS } -> "a port mapping is not of a port"

            else -> null
        }
    }

    /**
     * [text] decoded, once its format is this harness's: a file of another format is refused for its
     * format, before what that format holds is looked at.
     */
    private fun decoded(text: String): Kept {
        val format = malformedAs { (WIRE.parseToJsonElement(text) as? JsonObject)?.get(FORMAT_KEY)?.toString() }
        if (format != "$FORMAT") {
            val which = format?.let { "it is of format $it" } ?: "it names no format"
            throw HarnessException("$file is not what a batch on $serial keeps: $which, not $FORMAT")
        }
        return malformedAs { WIRE.decodeFromString(serializer<Kept>(), text) }
    }

    /** What [read] reads of the file; what it cannot is a [HarnessException]. */
    private fun <T> malformedAs(read: () -> T): T =
        try {
            read()
        } catch (malformed: SerializationException) {
            // Not a file this harness wrote, or cut short.
            throw HarnessException("$file is not what a batch on $serial keeps: ${malformed.message}", malformed)
        } catch (malformed: IllegalArgumentException) {
            // As above: kotlinx reports some malformed input as this.
            throw HarnessException("$file is not what a batch on $serial keeps: ${malformed.message}", malformed)
        }
}

/**
 * Writes [text] to [file] and waits for it to reach the disk, so the rename that follows never
 * leaves a file whose contents a power loss lost.
 */
private fun written(
    file: Path,
    text: String,
) {
    FileChannel
        .open(
            file,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        ).use {
            val bytes = ByteBuffer.wrap(text.toByteArray())
            while (bytes.hasRemaining()) it.write(bytes)
            it.force(true)
        }
}

/** Waits for [dir]'s entries, the rename into it among them, to reach the disk. */
private fun synced(dir: Path) {
    FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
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
    val state = env[STATE_HOME]?.let { Path.of(it) }?.takeIf { it.isAbsolute }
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

/** Closes [channel], which releases its lock, and lets this JVM take [held] again. */
private fun released(
    channel: FileChannel,
    held: Path,
) {
    try {
        channel.close()
    } finally {
        HELD.remove(held)
    }
}

/** The lock files, by real path, whose lock a batch in this JVM holds ([BatchJournal.lock]). */
private val HELD: MutableSet<Path> = ConcurrentHashMap.newKeySet()

/** A channel to take [file]'s lock by, the file made when it is not there. */
private fun lockChannel(file: Path): FileChannel =
    FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)

private val WIRE = Json { explicitNulls = true }
private const val FORMAT = 2
private const val FORMAT_KEY = "format"
private const val PREFIX = "pending-teardown-"
private const val STATE_HOME = "XDG_STATE_HOME"
private val PORTS = 1..65_535

/** The settings a journal holds: before the preparation's first change, then once the baseline is read. */
private val STAGES = setOf(PREPARED_SETTINGS, PREPARED_SETTINGS + TRACKED_SETTINGS)
private const val JOURNAL_DIR = "phoneagent-eval"
private val FILE_SAFE = ('A'..'Z').toSet() + ('a'..'z') + ('0'..'9') + setOf('.', '-')
