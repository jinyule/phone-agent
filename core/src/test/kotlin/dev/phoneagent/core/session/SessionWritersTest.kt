package dev.phoneagent.core.session

import dev.phoneagent.core.ports.StoragePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * The writer generations of one session ([SessionWriters]): a takeover fences the generation
 * before it, is refused while that one has a write in flight, and a generation's own revocation
 * fences only itself. A write counts as in flight until it ends, however it ends. Bounded: a
 * mutation that leaves a wait or a thread hanging fails the test instead of the build.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SessionWritersTest {
    private val writers = SessionWriters(StoragePath("sessions/s1"))

    /** What a write with a bug throws. */
    private class Boom : Error("bug in a write")

    @Test
    fun `a takeover fences the generation before, and the new one writes`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            val new = writers.acquire()
            val refused = assertThrows<SessionWriteException> { old.inFlight("append") { error("not run") } }
            assertTrue(refused.message.orEmpty().endsWith("taken over by a later run"), refused.message)
            assertEquals("taken over by a later run", old.revoked)
            assertEquals("written", new.inFlight("append") { "written" })
            assertNull(new.revoked)
        }

    @Test
    fun `a takeover while a write is in flight is refused and changes nothing`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val writing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    old.inFlight("append") {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            assertThrows<SessionBusyException> { writers.acquire() }
            assertNull(old.revoked, "the generation before keeps the log")
            assertEquals("again", old.inFlight("append") { "again" }, "and writes on")

            release.complete(Unit)
            writing.join()
            val new = writers.acquire()
            assertEquals("taken over by a later run", old.revoked)
            assertNull(new.revoked)
        }

    @Test
    fun `a write that fails with an IOException is no longer in flight`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            assertThrows<IOException> { old.inFlight("append") { throw IOException("disk") } }
            writers.acquire()
            assertEquals("taken over by a later run", old.revoked)
        }

    @Test
    fun `a write that fails with an Error is no longer in flight`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            assertThrows<Boom> { old.inFlight("append") { throw Boom() } }
            writers.acquire()
            assertEquals("taken over by a later run", old.revoked)
        }

    @Test
    fun `a write cancelled as it enters its storage call is no longer in flight`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            var ran = false
            val writing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    old.inFlight("open") {
                        currentCoroutineContext().job.cancel()
                        // A cancelled coroutine's withContext throws as it enters: the call never runs.
                        withContext(CoroutineName("storage")) { ran = true }
                    }
                }
            writing.join()
            assertTrue(writing.isCancelled)
            assertFalse(ran, "the storage call never ran")
            writers.acquire()
            assertEquals("taken over by a later run", old.revoked)
        }

    @Test
    fun `a write cancelled while it runs is no longer in flight`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            val entered = CompletableDeferred<Unit>()
            val writing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    old.inFlight("append") {
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
            entered.await()
            writing.cancel(CancellationException("stop"))
            writing.join()
            writers.acquire()
            assertEquals("taken over by a later run", old.revoked)
        }

    @Test
    fun `a generation that gives itself up fences only itself`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            val new = writers.acquire()
            old.revoke()
            assertEquals("taken over by a later run", old.revoked, "the first reason stays")
            assertNull(new.revoked, "the later generation is not fenced")
            assertEquals("written", new.inFlight("append") { "written" })
        }

    @Test
    fun `a generation given up refuses its writes, and the next one takes over at once`() =
        runTest(timeout = TIMEOUT) {
            val old = writers.acquire()
            old.revoke()
            val refused = assertThrows<SessionWriteException> { old.inFlight("append") { error("not run") } }
            assertTrue(refused.message.orEmpty().endsWith("given up"), refused.message)
            val new = writers.acquire()
            assertEquals("written", new.inFlight("append") { "written" })
        }

    @Test
    fun `on real threads no write of a generation runs once it was taken over`() {
        repeat(ROUNDS) { round ->
            val writers = SessionWriters(StoragePath("sessions/s$round"))
            val old = writers.acquire()
            val takenOver = AtomicBoolean(false)
            val running = AtomicInteger(0)
            val late = AtomicInteger(0)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(WRITERS + 1)
            try {
                val writes =
                    List(WRITERS) {
                        pool.submit {
                            start.await()
                            repeat(WRITES) { writeOnce(old, running, takenOver, late) }
                        }
                    }
                val taker =
                    pool.submit<Int> {
                        start.await()
                        takeOver(writers, takenOver)
                        running.get()
                    }
                start.countDown()
                assertEquals(0, taker.get(WAIT_S, TimeUnit.SECONDS), "round $round: a write ran during the takeover")
                writes.forEach { it.get(WAIT_S, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(0, late.get(), "round $round: a write of the generation before ran after the takeover")
        }
    }

    /** One write of [writer] on this thread; counts a write that runs although [takenOver]. */
    private fun writeOnce(
        writer: SessionWriters.Writer,
        running: AtomicInteger,
        takenOver: AtomicBoolean,
        late: AtomicInteger,
    ) {
        try {
            runBlocking {
                writer.inFlight("append") {
                    running.incrementAndGet()
                    if (takenOver.get()) late.incrementAndGet()
                    Thread.yield()
                    running.decrementAndGet()
                }
            }
        } catch (expected: SessionWriteException) {
            // Taken over: this generation writes no more; the test counts the writes that ran.
        }
    }

    /** Takes [writers] over, retrying while it is busy; marks [takenOver] once it succeeded. */
    private fun takeOver(
        writers: SessionWriters,
        takenOver: AtomicBoolean,
    ) {
        while (true) {
            try {
                writers.acquire()
                takenOver.set(true)
                return
            } catch (expected: SessionBusyException) {
                // A write is in flight: try again, as a run that resumes later would.
                Thread.yield()
            }
        }
    }

    private companion object {
        val TIMEOUT = 10.seconds
        const val ROUNDS = 200
        const val WRITERS = 3
        const val WRITES = 200
        const val WAIT_S = 20L
    }
}
