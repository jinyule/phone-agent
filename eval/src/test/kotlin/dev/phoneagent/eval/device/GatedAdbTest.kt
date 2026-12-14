package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A batch's adb, closed once its teardown begins. */
@Timeout(30)
class GatedAdbTest {
    private val fake = FakeAdb()
    private val release = Getprop("ro.build.version.release")

    @Test
    fun `once closed, a command is refused before it reaches the device, unless the teardown runs it`() {
        fake.answer(line(release), "16\n")
        val gate = GatedAdb(fake)
        assertEquals("16\n", gate.run(release).text)
        assertFalse(gate.isClosed)
        assertTrue(gate.close(Duration.ofSeconds(1)))
        assertTrue(gate.isClosed)
        val refused = assertThrows<AdbException> { gate.run(release) }
        assertEquals("${release.line} is not run: the batch is being torn down", refused.message)
        assertEquals("16\n", gate.tearingDown { gate.run(release) }.text)
        assertThrows<AdbException> { gate.run(release) }
        assertEquals(listOf(line(release), line(release)), fake.lines)
    }

    @Test
    fun `closing waits for the command in flight to end, and says when it did not in time`() {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val gate =
            GatedAdb { command ->
                started.countDown()
                finish.await(10, TimeUnit.SECONDS)
                fake.run(command)
            }
        val running = thread { gate.run(release) }
        started.await()
        assertFalse(gate.close(Duration.ofMillis(50)), "the command is still in flight")
        var closed: Boolean? = null
        val closing = thread { closed = gate.close(Duration.ofSeconds(10)) }
        Thread.sleep(50)
        assertEquals(emptyList<String>(), fake.lines, "the command has not ended")
        finish.countDown()
        closing.join()
        running.join()
        assertEquals(true, closed)
        assertEquals(listOf(line(release)), fake.lines)
    }
}
