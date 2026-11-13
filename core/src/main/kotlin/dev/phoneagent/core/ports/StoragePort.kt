package dev.phoneagent.core.ports

import java.io.IOException

/**
 * Byte storage rooted at an app-private directory (phase1 §3.9 rule 6). Paths are relative
 * [StoragePath]s; implementations map them below their root and never outside it.
 *
 * Every method may throw [IOException]; nothing else is part of the contract. Methods are
 * main-safe: implementations move blocking I/O off the caller's thread.
 */
public interface StoragePort {
    /** The whole content of [path], or `null` when it does not exist. */
    public suspend fun read(path: StoragePath): ByteArray?

    /**
     * The bytes of [path] from byte [offset] on, as the file holds them while this reads. [offset]
     * counts bytes from the start of the file: a caller that reads a file on as it grows passes
     * the number of bytes it has used so far. `null` when no file is at [path]; empty when the file
     * is no longer than [offset]. Reads only those bytes, so a file read on as it grows costs what
     * it grew. A negative [offset] is a caller's bug ([IllegalArgumentException]).
     *
     * Nothing is kept from one call to the next, so the port cannot tell how the file changed:
     * - a file cut back to [offset] bytes or fewer reads empty, like one that did not grow;
     * - a file cut back or replaced ([writeAtomically], or deleted and written again) and longer
     *   than [offset] reads the new file's bytes from [offset], whether or not they go on from
     *   what an earlier call returned.
     * Reading a file on is right only while its writer leaves the bytes before the caller's
     * offset as they were; the port does not check that.
     *
     * A read during a [StorageAppender.append] may return part of the bytes being appended, and an
     * append that failed may leave part of its bytes in the file. The last bytes returned can so be
     * a line still being written: a caller that reads lines takes only the bytes up to the last
     * `\n`, neither decoding the rest nor counting it in its next [offset], so that a later call
     * returns those bytes again, whole once their line has ended.
     */
    public suspend fun readFrom(
        path: StoragePath,
        offset: Long,
    ): ByteArray?

    /** Whether a file exists at [path]. */
    public suspend fun exists(path: StoragePath): Boolean

    /**
     * Replaces [path] with [bytes] atomically: readers see either the old or the new content,
     * never a mix. The content is durable (fsync) when this returns. Missing parent directories are
     * created, and durable too. When it throws, either content may be in place: a failure after
     * the new content became visible only leaves its durability unknown, so a caller never
     * concludes from the exception that the old content is still there.
     */
    public suspend fun writeAtomically(
        path: StoragePath,
        bytes: ByteArray,
    )

    /**
     * Opens [path] for appending, creating it and its parents if absent (durably, like
     * [writeAtomically]). At most one appender per path may be open at a time; the caller closes
     * it. When the caller is cancelled before it receives the handle, the implementation closes
     * the handle: nobody else can.
     */
    public suspend fun openAppender(path: StoragePath): StorageAppender

    /** Files directly inside [directory], sorted by name; empty when the directory does not exist. */
    public suspend fun list(directory: StoragePath): List<StoragePath>

    /** Deletes the file at [path]; returns whether it existed. */
    public suspend fun delete(path: StoragePath): Boolean
}

/**
 * Append-only handle from [StoragePort.openAppender]. Not thread-safe: one writer at a time.
 * After any [IOException] the handle's state is unknown and it must not be used again except to [close].
 */
public interface StorageAppender {
    /**
     * Appends [bytes] at the end of the file, all or nothing from the caller's view. On return the
     * bytes survive the death of this process but not necessarily a power loss; see [sync].
     */
    public suspend fun append(bytes: ByteArray)

    /** Forces everything appended so far to the storage device (fsync). */
    public suspend fun sync()

    /** Releases the handle. Idempotent. Does not imply [sync]. */
    public suspend fun close()
}

/**
 * A relative path below a [StoragePort] root: `/`-separated segments of `[A-Za-z0-9._-]`, never
 * `.` or `..`, no leading or trailing `/`. Construction rejects anything else, so a path can
 * never escape the root.
 */
@JvmInline
public value class StoragePath(
    /** The path, e.g. `sessions/s-1/session.jsonl`. */
    public val value: String,
) {
    init {
        val segments = value.split('/')
        require(value.isNotEmpty() && segments.all { SEGMENT.matches(it) && it != "." && it != ".." }) {
            "Invalid storage path '$value': expected relative segments of [A-Za-z0-9._-]"
        }
    }

    /** The last segment. */
    public val name: String get() = value.substringAfterLast('/')

    /** The containing directory, or `null` for a top-level path. */
    public val parent: StoragePath? get() = value.substringBeforeLast('/', "").ifEmpty { null }?.let(::StoragePath)

    /** The path of [child] (one or more segments) below this one. */
    public fun resolve(child: String): StoragePath = StoragePath("$value/$child")

    override fun toString(): String = value
}

private val SEGMENT = Regex("[A-Za-z0-9._-]{1,255}")
