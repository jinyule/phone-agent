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

/** The workers a test started through [withWorkers]. */
internal class Workers {
    private val started = mutableListOf<Worker>()

    fun start(
        name: String,
        body: () -> Unit,
    ): Worker = Worker(name, body).also { started += it }

    /** Joins every worker, each with a bound; the first failure, with the later ones suppressed. */
    fun joinAll(): Throwable? {
        var failure: Throwable? = null
        for (worker in started) {
            try {
                worker.joinBounded()
            } catch (unfinished: AssertionError) {
                // Kept, so that the other workers are still joined.
                failure = failure?.apply { addSuppressed(unfinished) } ?: unfinished
            }
        }
        return failure
    }
}

/**
 * Runs [body] with the [Workers] it starts its threads through. Then, also when [body] failed,
 * runs [open], which lets every worker finish, and joins them all. A failure of [body] is thrown
 * with the cleanup's failures suppressed; when [body] passed, the cleanup's first failure is.
 */
internal fun <T> withWorkers(
    open: () -> Unit,
    body: (Workers) -> T,
): T {
    val workers = Workers()
    val result =
        try {
            body(workers)
        } catch (failed: Throwable) {
            // The test's own failure stays the one reported.
            cleanUp(open, workers)?.let(failed::addSuppressed)
            throw failed
        }
    cleanUp(open, workers)?.let { throw it }
    return result
}

private fun cleanUp(
    open: () -> Unit,
    workers: Workers,
): Throwable? {
    val opening =
        try {
            open()
            null
        } catch (stuck: Throwable) {
            // Still join the workers; whatever they do is reported with this.
            stuck
        }
    val joining = workers.joinAll()
    return opening?.apply { joining?.let(::addSuppressed) } ?: joining
}
