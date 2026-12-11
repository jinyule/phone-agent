package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** Snapshots say how the display they were read from takes touches, as the accessibility service tells. */
@RunWith(AndroidJUnit4::class)
class DisplayTouchTest {
    private val fake = FakeHost()
    private val asked = ArrayList<Pair<Int, Size>>()
    private val touch = TouchSurface(GEOMETRY.width, GEOMETRY.height, 21, 500)

    /** [fake], answering [ScreenHost.touchOf] with [touch]. */
    private val host: ScreenHost =
        object : ScreenHost by fake {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface = touch.also { asked += displayId to size }
        }

    private fun TestScope.port(
        host: ScreenHost,
        surface: SurfaceRef = SurfaceRef(0, SurfaceKind.MAIN),
    ) = AndroidScreen(
        surface = surface,
        connection = { host },
        system = TestSystem(),
        analyzer = RefDiffAnalyzer(),
        options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
    )

    @Test
    fun aSnapshotSaysHowItsDisplayTakesTouches() =
        runTest {
            fake.show(button("OK", Rect(0, 1000, 500, 1100)))

            val snapshot = port(host).snapshot(SnapshotOptions())

            assertEquals(touch, snapshot.touch)
            assertEquals(0 to Size(GEOMETRY.width, GEOMETRY.height), asked.first())
        }

    @Test
    fun aBackgroundDisplaySaysHowItTakesTouchesNotHowTheMainOneDoes() =
        runTest {
            val size = Size(GEOMETRY.width, GEOMETRY.height)
            val background = TouchSurface(GEOMETRY.width, GEOMETRY.height, 30, 450)
            val root =
                node(
                    "android.widget.FrameLayout",
                    GEOMETRY.pixels,
                    APP,
                ).with(button("OK", Rect(0, 1000, 500, 1100)))
            fake.windows = mapOf(BACKGROUND to listOf(window(root, id = 1, layer = 1, displayId = BACKGROUND)))
            fake.sizes = mapOf(0 to size, BACKGROUND to size)
            val perDisplay =
                object : ScreenHost by fake {
                    override fun touchOf(
                        displayId: Int,
                        size: Size,
                    ): TouchSurface =
                        (
                            if (displayId ==
                                BACKGROUND
                            ) {
                                background
                            } else {
                                touch
                            }
                        ).also { asked += displayId to size }
                }

            val snapshot = port(perDisplay, SurfaceRef(BACKGROUND, SurfaceKind.AGENT)).snapshot(SnapshotOptions())

            assertEquals(background, snapshot.touch)
            assertEquals(setOf(BACKGROUND to size), asked.toSet())
        }

    @Test
    fun theScreenReadBackAfterAnActionSaysItToo() =
        runTest {
            fake.show(button("OK", Rect(0, 1000, 500, 1100)))

            val outcome = port(host).act(UiAction.Key(SystemKey.BACK), on = null, judged = null)

            assertEquals(touch, outcome.after?.touch)
        }

    @Test
    fun whenTheServiceDoesNotSayTheSnapshotDoesNotEither() =
        runTest {
            fake.show(button("OK", Rect(0, 1000, 500, 1100)))

            assertNull(port(fake).snapshot(SnapshotOptions()).touch)
        }

    @Test
    fun aTouchIsOfTheDisplayItIsFor() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                DisplayGeometry(1000, 2000, TouchSurface(1080, 2000, 24, 400))
            }
        assertEquals("Touch of 1080x2000 for a display of 1000x2000", error.message)
        assertEquals(touch, DisplayGeometry(GEOMETRY.width, GEOMETRY.height, touch).touch)
    }
}

/** A background display. */
private const val BACKGROUND = 7
