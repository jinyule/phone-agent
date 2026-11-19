package dev.phoneagent.app.adapters.surface

import org.junit.Assert.assertEquals
import org.junit.Test

/** Defaults of [SurfaceConfig] the design gives (the checks of bad values: [HelperSurfacesTest]). */
class SurfaceConfigTest {
    @Test
    fun aStartForTheUserVouchesForTwoSecondsByDefault() {
        // WP14 C r3, measured on an emulator for a cold start; phase 1 architecture §3.8 (C r4 K8).
        assertEquals(2_000L, SurfaceConfig().ownLaunchValidMs)
    }
}
