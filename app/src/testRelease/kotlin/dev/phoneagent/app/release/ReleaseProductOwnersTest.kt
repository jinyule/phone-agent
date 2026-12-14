package dev.phoneagent.app.release

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.productConfig
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A release build knows the app by the names core's tests take for it, as a debug build does
 * (`AppTasksTest`): a live import takes them for the ones a phone's policy judged with, and the
 * phone's APK may be either variant. A build type with names of its own (a resource of
 * `src/release`, a package suffix) fails here, or in debug's test, before a session of it is
 * imported.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseProductOwnersTest {
    @Test
    fun theReleaseProductKnowsThisAppByTheNamesCoreTestsTake() {
        val config = productConfig(ApplicationProvider.getApplicationContext<Context>())
        assertEquals(PRODUCT_OWN_PACKAGES, config.ownPackages)
        assertEquals(PRODUCT_OWN_LABELS, config.ownLabels)
    }
}
