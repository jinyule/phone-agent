package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.Forward
import dev.phoneagent.eval.device.ForwardList
import dev.phoneagent.eval.device.ForwardRemove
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

    @Test
    fun `a forward whose result is not known is removed where it is listed on the batch's own device only`() {
        val forward = PortMapping(PortMapping.Direction.FORWARD, PORT)
        // The device that lists it once the command is over, or none: the other device's case comes
        // last, as it keeps the journal.
        for (device in listOf(SERIAL, null, "emulator-5556")) {
            ready(runs = 1)
            adb.effect(line(Forward(PORT))) { throw AdbException("${Forward(PORT).line} did not end within PT2M") }
            var lists = 0
            adb.state(line(ForwardList)) {
                out(if (lists++ > 0 && device != null) "$device tcp:$PORT tcp:$PORT\n" else "")
            }
            val end = run(BOTH.take(1))
            val removed = line(ForwardRemove(PORT)) in adb.lines
            assertEquals(device == SERIAL, removed, "listed on $device: ${adb.lines}")
            if (device == "emulator-5556") {
                val otherwise = "${forward.what} is mapped otherwise than this batch may have made it: left as it is"
                assertEquals(listOf("removing the forward of $PORT: $otherwise"), end.teardown)
                assertTrue(forward in journal().left()?.mappings.orEmpty(), journal().left().toString())
            } else {
                assertEquals(emptyList<String>(), end.teardown, "listed on $device")
                assertEquals(null, journal().left(), "listed on $device")
            }
        }
    }

    @Test
    fun `each reverse is kept before its command runs`() {
        ready(runs = 1)
        val atReverse = mutableListOf<List<PortMapping>?>()
        adb.effect(line(Reverse(GATEWAY))) { atReverse += journal().left()?.mappings }
        run(BOTH.take(1))
        assertEquals(listOf(listOf(gatewayReverse)), atReverse)
    }

    @Test
    fun `a forward whose command failed is not removed by the teardown, nor kept`() {
        ready(runs = 1)
        adb.answer(line(Forward(PORT)), out("", exit = 1, stderr = "error: cannot bind"))
        val end = run(BOTH.take(1))
        assertTrue("cannot bind" in end.batch.stop.orEmpty(), end.toString())
        assertTrue(line(ForwardRemove(PORT)) !in adb.lines, adb.lines.toString())
        assertEquals(emptyList<String>(), end.teardown, end.toString())
        assertEquals(null, journal().left())
    }

    @Test
    fun `a mapping the last batch made that cannot be listed refuses the device, and what was kept stays`() {
        val lists =
            listOf(
                ReverseList to gatewayReverse,
                ForwardList to PortMapping(PortMapping.Direction.FORWARD, PORT),
            )
        for ((list, mapping) in lists) {
            journal().keep(leftBehind(), listOf(mapping))
            ready(runs = 0, A11Y to listOf(UNBOUND))
            adb.answer(line(list), out("", exit = 1, stderr = "error: closed"))
            val end = run(BOTH)
            val stop = end.batch.stop.orEmpty()
            assertTrue("putting back what it changed left: listing ${mapping.what}" in stop, stop)
            assertTrue(line(ListPackages) !in adb.lines, adb.lines.toString())
            assertEquals(listOf(mapping), journal().left()?.mappings, list.toString())
        }
    }

    @Test
    fun `the batch's own teardown closes the adb before its first command`() {
        ready(runs = 1)
        val closedAtUnpair = mutableListOf<Boolean>()
        adb.effect(UNPAIR) { closedAtUnpair += gate.isClosed }
        val end = run(BOTH.take(1))
        assertEquals(null, end.batch.stop, end.toString())
        assertEquals(listOf(true), closedAtUnpair)
    }
}
