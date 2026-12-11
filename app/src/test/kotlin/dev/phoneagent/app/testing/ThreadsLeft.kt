package dev.phoneagent.app.testing

import org.junit.Assert.assertEquals
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Joins each of [threads], for at most [hangSeconds] in all from now, and returns each one still alive
 * with its state and where it is: empty once all ended, and at once when they have.
 */
internal fun threadsLeft(
    hangSeconds: Long,
    threads: Collection<Thread>,
): List<String> {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(hangSeconds)
    // join(0) would wait for ever: each join gets at least a millisecond.
    threads.forEach { it.join(maxOf(1, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()))) }
    return threads.filter { it.isAlive }.map { "${it.name} ${it.state} at ${it.stackTrace.take(FRAMES_SHOWN)}" }
}

/**
 * What [body] gives, run while [release] holds the test's [threads]; then, whatever [body] did, [release]
 * is counted down and [threads], as they are by then, joined ([threadsLeft]). When [body] returned, this
 * fails naming each thread still alive; when [body] threw, that is the failure the test reports.
 */
internal fun <T> releasing(
    release: CountDownLatch,
    hangSeconds: Long,
    threads: Collection<Thread>,
    body: () -> T,
): T {
    val left = mutableListOf<String>()
    val result =
        try {
            body()
        } finally {
            release.countDown()
            left += threadsLeft(hangSeconds, threads)
        }
    assertEquals("threads of the test left running", emptyList<String>(), left)
    return result
}

/** How many frames of a thread left running [threadsLeft] shows. */
private const val FRAMES_SHOWN = 3
