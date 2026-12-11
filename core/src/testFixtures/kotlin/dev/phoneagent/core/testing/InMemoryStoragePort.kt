package dev.phoneagent.core.testing

import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import java.io.IOException

/**
 * In-memory [StoragePort] for tests, with fault injection. Shared by all core tests.
 *
 * Set [failSync] / [failAppend] / [failWrite] to make the next calls throw, [failing] for the
 * writes and appends of some paths only, or [syncFailures] /
 * [appendFailures] to make only the next n calls throw; [beforeAppend] runs inside every append
 * and [beforeSync] inside every sync (e.g. to suspend on a barrier, or to take virtual time);
 * [beforeAppendOf] runs inside every append too, with the bytes it appends, [beforeClose] inside
 * every close of an appender and [beforeRead] inside every [read], with the path.
 * [writes] counts atomic writes per path, [openAppenders] the appenders not closed yet, [linesRead]
 * the line ends [read] and [readFrom] returned per path.
 *
 * [readFrom] keeps nothing between calls, as the port's contract has it: it reads what [files] holds
 * at the call. An append here is seen in part only when it is made to fail (half its bytes stay);
 * a test stands for a line still being written, a file cut back or a file replaced by setting
 * [files] itself.
 */
class InMemoryStoragePort : StoragePort {
    val files = linkedMapOf<String, ByteArray>()
    val writes = mutableMapOf<String, Int>()
    val linesRead = mutableMapOf<String, Int>()
    var failSync = false
    var failAppend = false
    var failWrite = false
    val failing = mutableSetOf<String>()
    var syncFailures = 0
    var appendFailures = 0
    var beforeAppend: suspend () -> Unit = {}
    var beforeAppendOf: suspend (ByteArray) -> Unit = {}
    var beforeSync: suspend () -> Unit = {}
    var beforeClose: suspend () -> Unit = {}
    var beforeRead: suspend (String) -> Unit = {}

    /** Syncs that succeeded so far (an injected failure does not count). */
    var syncCount = 0
        private set

    /** Appenders opened and not closed yet. */
    var openAppenders = 0
        private set

    /** What [path] holds, as UTF-8 text; fails when nothing was written there. */
    fun text(path: String): String = files.getValue(path).decodeToString()

    private fun consume(counter: kotlin.reflect.KMutableProperty0<Int>): Boolean {
        val left = counter.get()
        if (left > 0) counter.set(left - 1)
        return left > 0
    }

    override suspend fun read(path: StoragePath): ByteArray? {
        beforeRead(path.value)
        return files[path.value]?.copyOf()?.also { counted(path, it) }
    }

    override suspend fun readFrom(
        path: StoragePath,
        offset: Long,
    ): ByteArray? {
        require(offset >= 0) { "offset must be >= 0, got $offset" }
        val bytes = files[path.value] ?: return null
        return bytes.copyOfRange(minOf(offset, bytes.size.toLong()).toInt(), bytes.size).also { counted(path, it) }
    }

    private fun counted(
        path: StoragePath,
        bytes: ByteArray,
    ) {
        linesRead.merge(path.value, bytes.count { it == '\n'.code.toByte() }, Int::plus)
    }

    override suspend fun exists(path: StoragePath): Boolean = path.value in files

    override suspend fun writeAtomically(
        path: StoragePath,
        bytes: ByteArray,
    ) {
        if (failWrite || path.value in failing) throw IOException("injected write failure")
        files[path.value] = bytes.copyOf()
        writes.merge(path.value, 1, Int::plus)
    }

    override suspend fun openAppender(path: StoragePath): StorageAppender {
        files.putIfAbsent(path.value, ByteArray(0))
        openAppenders++
        return object : StorageAppender {
            override suspend fun append(bytes: ByteArray) {
                beforeAppend()
                beforeAppendOf(bytes)
                if (failAppend || path.value in failing || consume(::appendFailures)) {
                    // A torn write: half of the bytes reach the file before the failure.
                    files[path.value] = files.getValue(path.value) + bytes.copyOf(bytes.size / 2)
                    throw IOException("injected append failure")
                }
                files[path.value] = files.getValue(path.value) + bytes
            }

            override suspend fun sync() {
                beforeSync()
                if (failSync || consume(::syncFailures)) throw IOException("injected sync failure")
                syncCount++
            }

            override suspend fun close() {
                beforeClose()
                openAppenders--
            }
        }
    }

    override suspend fun list(directory: StoragePath): List<StoragePath> =
        files.keys
            .filter { it.substringBeforeLast('/', "") == directory.value }
            .sorted()
            .map(::StoragePath)

    override suspend fun delete(path: StoragePath): Boolean = files.remove(path.value) != null
}
