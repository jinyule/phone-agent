package dev.phoneagent.app.platform

import org.junit.Assert.assertEquals
import org.junit.Test

/** [PlatformTextTable] on the JVM; `PlatformTextDeviceTest` runs the same table on a device. */
class PlatformTextJvmTest {
    @Test
    fun theTableHoldsOnTheJvm() {
        assertEquals("", PlatformTextTable.mismatches().joinToString("\n"))
    }
}
