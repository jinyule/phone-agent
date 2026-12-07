package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A read asks its caller whether to go on ([ScreenReader.read]'s `going`) before each blocking
 * query it makes: a window's root, a node's child. A caller that no longer wants it stops it there.
 */
@RunWith(AndroidJUnit4::class)
class ReadCheckTest {
    /** One window: a root with three rows, the first of them with two texts (five child queries). */
    private val windows =
        listOf(
            window(
                node("android.widget.FrameLayout", GEOMETRY.pixels).with(
                    node("android.widget.LinearLayout", Rect(0, 0, 1000, 100)).with(
                        button("Wi-Fi", Rect(0, 0, 500, 100)),
                        button("On", Rect(500, 0, 1000, 100)),
                    ),
                    button("Bluetooth", Rect(0, 100, 1000, 200)),
                    button("Display", Rect(0, 200, 1000, 300)),
                ),
            ),
        )

    private class Stopped : RuntimeException("the caller no longer wants the read")

    @Test
    fun aReadChecksBeforeEveryRootAndEveryChildItQueries() {
        var checks = 0

        ScreenReader.read(windows, GEOMETRY, OWN) { checks++ }

        // The window's root is queried for the system-bar check, its package and its walk;
        // then each of the five children.
        assertEquals(3 + 5, checks)
    }

    @Test
    fun aReadItsCallerNoLongerWantsEndsAtTheNextCheck() {
        var checks = 0

        assertThrows(Stopped::class.java) {
            ScreenReader.read(windows, GEOMETRY, OWN) {
                // The first check of the walk, before the root's first child is queried.
                if (++checks == 4) throw Stopped()
            }
        }
        assertEquals(4, checks)
    }
}
