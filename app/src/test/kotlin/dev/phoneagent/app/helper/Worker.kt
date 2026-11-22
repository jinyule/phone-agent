package dev.phoneagent.app.helper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** How long a test waits for a barrier or a worker. */
internal const val WORKER_WAIT_SECONDS = 10L

/**
 * A thread a test starts: [joinBounded] waits a bounded time for it and throws on the test's
 * thread what [body] threw, so a failed assertion in it fails the test.
 */
internal class Worker(
    name: String,
    body: () -> Unit,
) {
    @Volatile
    private var failure: Throwable? = null

    private val thread =
        thread(isDaemon = true, name = name) {
            try {
                body()
            } catch (broken: Throwable) {
                // Thrown again by joinBounded() on the test's thread, where JUnit sees it.
                failure = broken
            }
        }

    /** Waits until this worker waits for a lock, or has finished without waiting. */
    fun awaitBlockedOrDone() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORKER_WAIT_SECONDS)
        while (thread.isAlive && thread.state != Thread.State.BLOCKED) {
            assertTrue("${thread.name} neither finished nor waited", System.nanoTime() < deadline)
            Thread.yield()
        }
    }

    fun joinBounded() {
        thread.join(TimeUnit.SECONDS.toMillis(WORKER_WAIT_SECONDS))
        assertFalse("${thread.name} did not finish", thread.isAlive)
        failure?.let { throw AssertionError("${thread.name} failed", it) }
    }
}

internal fun CountDownLatch.awaitBounded() =
    assertTrue("barrier timed out", await(WORKER_WAIT_SECONDS, TimeUnit.SECONDS))
