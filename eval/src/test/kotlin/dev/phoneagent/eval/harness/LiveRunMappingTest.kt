package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.ListPackages
import dev.phoneagent.eval.device.PortMapping
import dev.phoneagent.eval.device.Reverse
import dev.phoneagent.eval.device.ReverseList
import dev.phoneagent.eval.device.ReverseRemove
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** How a live batch keeps the port mappings it makes, and what its teardown and the next batch do with them. */
@Timeout(60)
internal class LiveRunMappingTest : LiveRunBench() {
    private val webReverse get() = PortMapping(PortMapping.Direction.REVERSE, web.address.port)
    private val gatewayReverse = PortMapping(PortMapping.Direction.REVERSE, GATEWAY)

    @Test
    fun `a reverse whose command failed is not kept as made, so the next batch leaves one like it alone`() {
        ready(runs = 1)
        val webPort = web.address.port
        adb.answer(line(Reverse(webPort)), out("", exit = 1, stderr = "error: closed"))
        adb.answer(line(ReverseRemove(GATEWAY)), out("", exit = 1, stderr = "error: closed"))
        val first = run(BOTH.take(1))
        assertTrue(first.teardown.any { it.startsWith("removing the reverse of $GATEWAY") }, first.toString())
        assertEquals(listOf(gatewayReverse), journal().left()?.mappings)
        ready(runs = 1)
        adb.answer(line(ReverseList), "UsbFfs tcp:$webPort tcp:$webPort\n")
        run(BOTH.take(1))
        val checked = adb.lines.indexOf(line(ListPackages))
        assertTrue(checked >= 0, adb.lines.toString())
        assertTrue(line(ReverseRemove(webPort)) !in adb.lines.take(checked), adb.lines.toString())
    }

    @Test
    fun `a reverse whose result is not known stays kept, and the teardown removes it where it is listed as made`() {
        for (listed in listOf(true, false)) {
            ready(runs = 1)
            val webPort = web.address.port
            adb.effect(
                line(Reverse(webPort)),
            ) { throw AdbException("${Reverse(webPort).line} did not end within PT2M") }
            var kept: List<PortMapping>? = null
            var lists = 0
            adb.state(line(ReverseList)) {
                if (lists++ > 0) kept = journal().left()?.mappings
                out(if (lists > 1 && listed) "UsbFfs tcp:$webPort tcp:$webPort\n" else "")
            }
            val end = run(BOTH.take(1))
            assertTrue("did not end within" in end.batch.stop.orEmpty(), end.toString())
            assertEquals(listOf(gatewayReverse, webReverse), kept, "listed $listed")
            val removed = line(ReverseRemove(webPort)) in adb.lines
            assertEquals(listed, removed, adb.lines.toString())
            assertEquals(emptyList<String>(), end.teardown, "listed $listed")
            assertEquals(null, journal().left(), "listed $listed")
        }
    }
}
