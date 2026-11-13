package dev.phoneagent.core.session

import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.FileNotFoundException
import java.io.IOException

/** Reading a log on as it grows: what [SessionStore.read] reads, a whole line at a time, each once. */
class SessionFollowerTest {
    private val storage = InMemoryStoragePort()
    private val files = SessionFiles(storage, StoragePath("sessions/s1"))
    private val log = "sessions/s1/session.jsonl"
    private var now = 100L
    private val clock = Clock { now++ }

    private suspend fun store() =
        SessionStore.create(files, SessionSamples.session, SessionSamples.task, SessionSamples.start, clock)

    @Test
    fun `each call returns the records appended since the last, as a whole read has them`() =
        runTest {
            val store = store()
            val follower = SessionFollower(files)
            assertEquals(listOf(SessionRecord(1, 100, SessionSamples.start)), follower.next())
            assertEquals(emptyList<SessionRecord>(), follower.next(), "nothing new")
            store.append(TurnStarted(1))
            store.append(StepStarted(1, 1))
            val later = follower.next()
            assertEquals(4, storage.linesRead[log], "header, task/start, turn/start, step/start: each read once")
            assertEquals(SessionStore.read(files).records.drop(1), later)
        }

    @Test
    fun `a line not ended yet is left for a later call`() =
        runTest {
            val store = store()
            val follower = SessionFollower(files)
            follower.next()
            val record = store.append(TurnStarted(1))
            val whole = storage.files.getValue(log)
            val line = SessionCodec().encode(record).length + 1
            storage.files[log] = whole.copyOf(whole.size - line / 2)
            assertEquals(emptyList<SessionRecord>(), follower.next(), "half a line")
            storage.files[log] = whole
            assertEquals(listOf(record), follower.next())
        }

    @Test
    fun `a missing or unreadable log changes nothing, so the same bytes are read again`() =
        runTest {
            val failing = Failing(storage)
            val follower = SessionFollower(SessionFiles(failing, StoragePath("sessions/s1")))
            assertThrows<FileNotFoundException> { follower.next() }
            store()
            failing.fail = true
            assertThrows<IOException> { follower.next() }
            failing.fail = false
            assertEquals(listOf(SessionRecord(1, 100, SessionSamples.start)), follower.next())
        }

    @Test
    fun `a log that breaks the format stays broken, a seq gap across reads included`() =
        runTest {
            val store = store()
            val follower = SessionFollower(files)
            follower.next()
            store.append(TurnStarted(1))
            val codec = SessionCodec()
            val gap = codec.encode(SessionRecord(4, 200, StepStarted(1, 1))) + "\n"
            storage.files[log] = storage.files.getValue(log) + gap.encodeToByteArray()
            val corrupted = assertThrows<SessionCorruptedException> { follower.next() }
            assertEquals("session log line 4: expected seq 3, found 4", corrupted.message)
            storage.files[log] = storage.files.getValue(log).copyOf(storage.files.getValue(log).size - gap.length)
            assertSame(corrupted, assertThrows<SessionCorruptedException> { follower.next() }, "broken for good")
        }

    @Test
    fun `the header comes first, checked`() =
        runTest {
            val header = SessionCodec().encodeHeader(SessionSamples.header.copy(version = 99))
            storage.files[log] = "$header\n".encodeToByteArray()
            assertThrows<UnsupportedSessionVersionException> { SessionFollower(files).next() }
        }

    /** [storage], whose reads from an offset fail while [fail]. */
    private class Failing(
        private val storage: StoragePort,
    ) : StoragePort by storage {
        var fail = false

        override suspend fun readFrom(
            path: StoragePath,
            offset: Long,
        ): ByteArray? = if (fail) throw IOException("injected read failure") else storage.readFrom(path, offset)
    }
}
