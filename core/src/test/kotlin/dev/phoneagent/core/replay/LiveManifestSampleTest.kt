package dev.phoneagent.core.replay

import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The sample `live.json` of core's test fixtures, which the eval harness's tests write byte for
 * byte: the import reads it, as it writes it, and a phone's owners are in it.
 */
class LiveManifestSampleTest {
    @Test
    fun `the harness's live json is one the import reads, in the import's own layout`() {
        val text = checkNotNull(javaClass.classLoader.getResource(SAMPLE)).readText()
        val manifest = LiveManifest.decode(text)
        assertEquals(text, LiveManifest.encode(manifest))
        assertEquals(LivePool.TUNING to LiveMode.B, manifest.pool to manifest.mode)
        assertEquals(Assembly(PRODUCT_OWN_PACKAGES, PRODUCT_OWN_LABELS), manifest.assembly)
    }

    private companion object {
        const val SAMPLE = "dev/phoneagent/core/testing/live.json"
    }
}
