package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A read asks its caller whether to go on ([ScreenReader.read]'s `going`) before each blocking
 * query it makes: a window's root, a node's child. A caller that no longer wants it stops it there.
 * A capture of the port gives its read that check: once the capture is stopped, its read goes on
 * to no other query.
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

    @Test
    fun aCaptureStoppedWhileItsReadListsTheWindowsLooksAtNoWindowAgain() =
        runTest(timeout = 10.seconds) {
            val host = FakeHost()
            host.show(button("Wi-Fi", Rect(0, 0, 1000, 100)))
            val port = mainPort(host)
            val shown = host.windows.getValue(0)
            lateinit var capture: Job
            var stopped = false
            var lookedAtAfter = 0
            // The read's first look at the windows stops the capture: each later pass over them
            // (each with its root queries) would come after a check.
            host.windows =
                mapOf(
                    0 to
                        object : AbstractList<AccessibilityWindowInfo>() {
                            override val size: Int get() = shown.size

                            override fun get(index: Int): AccessibilityWindowInfo {
                                if (stopped) lookedAtAfter++ else capture.cancel()
                                stopped = true
                                return shown[index]
                            }
                        },
                )

            capture = launch { port.snapshot() }
            testScheduler.advanceUntilIdle()

            assertTrue("stopped in its read", stopped && capture.isCancelled)
            assertEquals("windows looked at once stopped", 0, lookedAtAfter)
        }
}
