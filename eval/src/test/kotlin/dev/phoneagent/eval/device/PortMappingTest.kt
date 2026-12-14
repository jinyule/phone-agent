package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The port mappings a batch makes, and how `--list` shows them. */
class PortMappingTest {
    @Test
    fun `each line of a list is its device, and the ports it maps from and to when they are tcp ports`() {
        val listed =
            "UsbFfs tcp:3425 tcp:3425\nemulator-5554\ttcp:47311 tcp:1\nx localabstract:y tcp:2\nlonely tcp:5\n\n"
        assertEquals(
            listOf(
                ListedMapping("UsbFfs", 3425, 3425),
                ListedMapping("emulator-5554", 47311, 1),
                ListedMapping("x", null, 2),
            ),
            listedMappings(listed),
        )
    }

    @Test
    fun `a mapping says which way it goes`() {
        assertEquals(
            listOf("the device's port 1 reversed", "the computer's port 2 forwarded"),
            listOf(
                PortMapping(PortMapping.Direction.REVERSE, 1).what,
                PortMapping(PortMapping.Direction.FORWARD, 2).what,
            ),
        )
    }
}
