package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A read asks its caller whether to go on ([ScreenReader.read]'s `going`) before each blocking
 * query it makes: a window's root, a node's child. A caller that no longer wants it stops it there.
 * A capture of the port gives its read that check and makes the same check before each of its own
 * blocking calls (a lookup of the system, the capture of a window marked secure): once the
 * capture is stopped, it goes on to no other query.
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
    fun aReadChecksBeforeItQueriesTheRootOfAWindowItDoesNotRead() {
        var checks = 0
        val keyboard =
            window(
                node("android.inputmethodservice.KeyboardView", Rect(0, 1500, 1000, 2000), "com.example.keyboard"),
                id = 2,
                layer = 2,
                type = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            )

        ScreenReader.read(windows + keyboard, GEOMETRY, OWN) { checks++ }

        // As above, and the keyboard's root, queried for its package alone, as a window a touch may land on.
        assertEquals(3 + 5 + 1, checks)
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

    /** A port whose window is marked secure, its windows listed through [looked] (each look counted). */
    private suspend fun TestScope.markedSecure(
        host: FakeHost,
        system: ScreenSystem,
        looked: () -> Unit,
    ): AndroidScreen {
        host.show(button("Wi-Fi", Rect(0, 0, 1000, 100)))
        host.takeWindowShot = { Screenshot.Secure }
        val port = mainPort(host, system)
        assertNull("marked secure", port.frame())
        val shown = host.windows.getValue(0)
        host.windows =
            mapOf(
                0 to
                    object : AbstractList<AccessibilityWindowInfo>() {
                        override val size: Int get() = shown.size

                        override fun get(index: Int): AccessibilityWindowInfo {
                            looked()
                            return shown[index]
                        }
                    },
            )
        return port
    }

    @Test
    fun aCaptureOfAWindowMarkedSecureLooksAtTheWindowsOnlyInItsRead() =
        runTest(timeout = 10.seconds) {
            val host = FakeHost()
            var looks = 0
            var looksAtTheCapture = -1
            val port = markedSecure(host, TestSystem()) { looks++ }
            host.takeWindowShot = {
                looksAtTheCapture = looks
                Screenshot.Secure
            }
            looks = 0
            ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
            val readsOwn = looks

            looks = 0
            port.snapshot()

            // The window captured again is the one the read found on top: no window is queried again for it.
            assertEquals(readsOwn, looksAtTheCapture)
            assertEquals(readsOwn, looks)
        }

    @Test
    fun aCaptureStoppedAtItsReadsLastLookAtTheWindowsDoesNotCaptureTheSecureWindowAgain() =
        runTest(timeout = 10.seconds) {
            val host = FakeHost()
            var looks = 0
            var stopAt = -1
            lateinit var capture: Job
            val port =
                markedSecure(host, TestSystem()) {
                    if (++looks == stopAt) capture.cancel()
                }
            looks = 0
            ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
            stopAt = looks
            looks = 0
            val shots = host.windowShots.size

            capture = launch { port.snapshot() }
            testScheduler.advanceUntilIdle()

            assertTrue("stopped in its read", looks >= stopAt && capture.isCancelled)
            assertEquals("windows captured once stopped", shots, host.windowShots.size)
        }

    @Test
    fun aCaptureStoppedWhileItAsksWhetherTheDeviceIsLockedDoesNotCaptureTheSecureWindowAgain() =
        runTest(timeout = 10.seconds) {
            val host = FakeHost()
            var stopping = false
            lateinit var capture: Job
            val system =
                object : ScreenSystem by TestSystem() {
                    override fun locked(): Boolean {
                        if (stopping) capture.cancel()
                        return false
                    }
                }
            val port = markedSecure(host, system) {}
            val shots = host.windowShots.size
            stopping = true

            capture = launch { port.snapshot() }
            testScheduler.advanceUntilIdle()

            assertTrue(capture.isCancelled)
            assertEquals("windows captured once stopped", shots, host.windowShots.size)
        }
}
