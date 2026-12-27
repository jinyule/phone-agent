package dev.phoneagent.app.adapters.surface

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(AndroidJUnit4::class)
class AndroidSurfaceDeviceTest {
    /** Compared with the times of accessibility events, which are of this clock ([HeldDisplay.forget]). */
    @Test
    fun itsUptimeIsTheClockOfTheAccessibilityEvents() {
        val main = Looper.getMainLooper()
        val device =
            AndroidSurfaceDevice(
                ApplicationProvider.getApplicationContext<Context>(),
                Handler(main),
                MutableStateFlow(null),
            )
        val before = SystemClock.uptimeMillis() to device.uptimeMs()
        shadowOf(main).idleFor(Duration.ofSeconds(5))
        val after = SystemClock.uptimeMillis() to device.uptimeMs()

        assertEquals("the clock moved", 5_000L, after.first - before.first)
        assertEquals(listOf(before.first, after.first), listOf(before.second, after.second))
    }
}
