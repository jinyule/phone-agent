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
    fun `a line not ended yet is neither decoded nor read past, wherever it is cut, its line end included`() =
        runTest {
            val store = store()
            val watched = Watched(storage)
            val follower = SessionFollower(SessionFiles(watched, StoragePath("sessions/s1")))
            follower.next()
            val ended = storage.files.getValue(log).size
            val record = store.append(TurnStarted(1))
            val whole = storage.files.getValue(log)
            val cuts = ended until whole.size
            val early =
                cuts.mapNotNull { cut ->
                    storage.files[log] = whole.copyOf(cut)
                    follower.next().takeIf { it.isNotEmpty() }?.let { "cut at ${cut - ended}: $it" }
                }
            assertEquals(emptyList<String>(), early, "every cut, the one before the line end included")
            storage.files[log] = whole
            assertEquals(listOf(record), follower.next())
            assertEquals(emptyList<SessionRecord>(), follower.next(), "taken once")
            val offsets = listOf(0L) + List(cuts.count() + 1) { ended.toLong() } + whole.size.toLong()
            assertEquals(offsets, watched.offsets, "each read from the end of the last whole line")
        }

    @Test
    fun `a read ending in a line not ended yet returns the whole lines before it now, that line later`() =
        runTest {
            val store = store()
            val follower = SessionFollower(files)
            follower.next()
            val first = store.append(TurnStarted(1))
            val second = store.append(StepStarted(1, 1))
            val whole = storage.files.getValue(log)
            storage.files[log] = whole.copyOf(whole.size - 1)
            assertEquals(listOf(first), follower.next(), "the second line lacks its line end")
            storage.files[log] = whole
            assertEquals(listOf(second), follower.next())
        }

    @Test
    fun `a line torn by a failed append is never taken, and reading goes on past the reopen that cuts it`() =
        runTest {
            val store = store()
            val follower = SessionFollower(files)
            follower.next()
            storage.appendFailures = 1
            assertThrows<SessionWriteException> { store.append(TurnStarted(1)) }
            assertEquals(emptyList<SessionRecord>(), follower.next(), "half a line")
            val opened = SessionStore.open(files, clock)
            assertEquals(3, opened.log.truncatedTail?.line, "the repair cut the torn line")
            val again = opened.store.append(TurnStarted(1))
            assertEquals(listOf(again), follower.next())
        }

    @Test
    fun `a missing or unreadable log changes nothing, so the same bytes are read again`() =
        runTest {
            val failing = Watched(storage)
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
    fun `a record of an unknown type is named by the line counted across reads, an ignored record included`() =
        runTest {
            val store = store()
            val follower = SessionFollower(files)
            assertEquals(1, follower.next().size, "header, task/start")
            store.append(TurnStarted(1))
            assertEquals(1, follower.next().size, "turn/start, line 3")
            val ignorable = """{"seq":3,"time":102,"type":"future/ignorable","ignorable":true,"data":{}}""" + "\n"
            storage.files[log] = storage.files.getValue(log) + ignorable.take(20).encodeToByteArray()
            assertEquals(emptyList<SessionRecord>(), follower.next(), "half a line, not counted yet")
            storage.files[log] = storage.files.getValue(log) + ignorable.drop(20).encodeToByteArray()
            assertEquals(emptyList<SessionRecord>(), follower.next(), "the ignorable record, line 4, skipped")
            val unknown = """{"seq":$UNCHECKED_SEQ,"time":103,"type":"future/required","data":{}}""" + "\n"
            storage.files[log] = storage.files.getValue(log) + unknown.encodeToByteArray()
            val error = assertThrows<UnknownEventTypeException> { follower.next() }
            assertEquals(5, error.line)
            assertEquals(UNCHECKED_SEQ, error.seq)
            assertEquals(
                "session log line 5: unknown event type 'future/required' at seq $UNCHECKED_SEQ (not ignorable)",
                error.message,
            )
            assertSame(error, assertThrows<UnknownEventTypeException> { follower.next() }, "broken for good")
        }

    @Test
    fun `the header comes first, checked`() =
        runTest {
            val header = SessionCodec().encodeHeader(SessionSamples.header.copy(version = 99))
            storage.files[log] = "$header\n".encodeToByteArray()
            assertThrows<UnsupportedSessionVersionException> { SessionFollower(files).next() }
        }

    private companion object {
        /** A seq far from the log's order, as the record has it: decoded before the order is checked. */
        const val UNCHECKED_SEQ = 59_162_407_318L
    }

    /** [storage], whose reads from an offset fail while [fail]; [offsets] has the offset of each. */
    private class Watched(
        private val storage: StoragePort,
    ) : StoragePort by storage {
        var fail = false
        val offsets = mutableListOf<Long>()

        override suspend fun readFrom(
            path: StoragePath,
            offset: Long,
        ): ByteArray? {
            offsets += offset
            return if (fail) throw IOException("injected read failure") else storage.readFrom(path, offset)
        }
    }
}
