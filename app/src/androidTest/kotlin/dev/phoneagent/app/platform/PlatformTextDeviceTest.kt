package dev.phoneagent.app.platform

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [PlatformTextTable] on a device, where java.util.regex is ICU; `PlatformTextJvmTest` runs the same
 * table on the JVM. Needs no permission, no accessibility service and no screen:
 * ```
 * adb -s <device> shell am instrument -w -e class dev.phoneagent.app.platform.PlatformTextDeviceTest \
 *     dev.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 * Every cell is logged under tag `WPICU` with what it gave, so the run is evidence on its own.
 */
@RunWith(AndroidJUnit4::class)
class PlatformTextDeviceTest {
    @Test
    fun theTableHoldsOnTheDevice() {
        val cells = PlatformTextTable.cells()
        cells.forEach { cell -> Log.i(TAG, "${cell.name} => ${cell.actual()}") }
        val mismatches = PlatformTextTable.mismatches()
        Log.i(TAG, "${cells.size} cells, ${mismatches.size} mismatches")
        assertEquals("", mismatches.joinToString("\n"))
    }

    private companion object {
        const val TAG = "WPICU"
    }
}
