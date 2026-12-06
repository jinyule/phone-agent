package dev.phoneagent.app.adapters.surface

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/** The app's one set of agent displays. */
@RunWith(AndroidJUnit4::class)
class AppSurfacesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun everyCallerOfTheAppGetsTheSameOne() {
        val first = AppSurfaces.of(context)

        assertSame(first, AppSurfaces.of(context.applicationContext))
        assertSame(first, AppSurfaces.of(context))
    }

    @Test
    fun anInstalledOneIsTheApps() =
        runTest {
            val installed =
                helperSurfaces(FakeSource(), FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))

            AppSurfaces.install(context, installed)

            assertSame(installed, AppSurfaces.of(context))
        }
}
