package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.JvmShutdownHooks
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A batch's teardown runs once, by the batch or by the JVM's shutdown hook, called here as the hook would. */
@Timeout(TEST_SECONDS)
class OnceTeardownTest {
    private val runs = AtomicInteger()

    @Test
    fun `the teardown runs once, for whoever asks first`() {
        val teardown = OnceTeardown { listOf("problem ${runs.incrementAndGet()}") }
        assertEquals(listOf("problem 1"), teardown.run())
        assertNull(teardown.run())
        assertTrue(teardown.onShutdown(Duration.ofSeconds(WAIT_SECONDS)))
        assertEquals(1, runs.get())
    }

    @Test
    fun `the hook runs a teardown nobody began on a thread of its own, and the batch then finds it claimed`() {
        var on: String? = null
        val teardown =
            OnceTeardown {
                runs.incrementAndGet()
                on = Thread.currentThread().name
                emptyList()
            }
        assertTrue(teardown.onShutdown(Duration.ofSeconds(WAIT_SECONDS)))
        assertEquals("eval-teardown", on)
        assertNull(teardown.run())
        assertEquals(1, runs.get())
    }

    @Test
    fun `the hook waits for a teardown the batch began instead of running it again, and gives up at its deadline`() {
        val began = CountDownLatch(1)
        val release = CountDownLatch(1)
        val teardown =
            OnceTeardown {
                runs.incrementAndGet()
                began.countDown()
                release.await()
                listOf("left")
            }
        var batch: List<String>? = null
        val batchThread = thread { batch = teardown.run() }
        assertTrue(began.await(WAIT_SECONDS, TimeUnit.SECONDS))
        val start = System.nanoTime()
        assertFalse(teardown.onShutdown(Duration.ofMillis(SHORT_MS)))
        assertTrue(Duration.ofNanos(System.nanoTime() - start) >= Duration.ofMillis(SHORT_MS))
        release.countDown()
        assertTrue(teardown.onShutdown(Duration.ofSeconds(WAIT_SECONDS)))
        batchThread.join()
        assertEquals(listOf("left"), batch)
        assertEquals(1, runs.get())
    }

    @Test
    fun `the JVM's hooks take a hook and give it back`() {
        val hook = JvmShutdownHooks.add {}
        hook.close()
        hook.close()
    }
}

private const val TEST_SECONDS = 30L
private const val WAIT_SECONDS = 10L
private const val SHORT_MS = 100L
