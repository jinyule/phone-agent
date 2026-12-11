package dev.phoneagent.app.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** [withWorkers]: the gate opens and every worker is joined however the test body ends. */
class WorkersTest {
    private val gate = CountDownLatch(1)
    private val finished = AtomicInteger()

    private fun Workers.waiting(name: String) =
        start(name) {
            gate.awaitBounded()
            finished.incrementAndGet()
        }

    @Test
    fun aFailedBodyIsReportedAfterTheGateOpenedAndEveryWorkerWasJoined() {
        val thrown =
            assertThrows(BodyFailed::class.java) {
                withWorkers(open = gate::countDown) { workers ->
                    workers.waiting("first")
                    workers.waiting("second")
                    throw BodyFailed()
                }
            }

        assertEquals(2, finished.get())
        assertEquals(emptyList<Throwable>(), thrown.suppressed.toList())
    }

    @Test
    fun aFailedWorkerIsReportedAfterTheOthersWereJoined() {
        val thrown =
            assertThrows(AssertionError::class.java) {
                withWorkers(open = gate::countDown) { workers ->
                    workers.start("failing") { throw BodyFailed() }
                    workers.waiting("waiting")
                }
            }

        assertEquals("failing failed", thrown.message)
        assertTrue(thrown.cause is BodyFailed)
        assertEquals(1, finished.get())
    }

    @Test
    fun aWorkerFailureIsAddedToAFailedBody() {
        val thrown =
            assertThrows(BodyFailed::class.java) {
                withWorkers(open = gate::countDown) { workers ->
                    workers.start("failing") { throw BodyFailed() }
                    workers.waiting("waiting")
                    throw BodyFailed()
                }
            }

        assertEquals(listOf("failing failed"), thrown.suppressed.map { it.message })
        assertEquals(1, finished.get())
    }

    private class BodyFailed : RuntimeException()
}
