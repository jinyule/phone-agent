package dev.phoneagent.app.adapters.screen

import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.floor

/**
 * Where a touch at a cell goes down, as this port aims it ([DisplayGeometry.toPixel]) and sends it
 * ([Actuator.tapAt]): on a background display the helper's whole pixel ([HelperInput]); on the
 * main display the gesture's point, which a view takes in the pixel it lies in. The policy judges
 * the touch by the cells that down may be in ([ScreenPixels.reach]), so every down must be in one.
 * The aims and downs pinned here are worked out by hand; a change to the mapping fails them.
 */
@RunWith(AndroidJUnit4::class)
class DownReachTest {
    /** A display of [width] x [height] pixels. */
    private class Display(
        val width: Int,
        val height: Int,
    )

    private val displays =
        listOf(
            Display(64, 2400),
            Display(240, 320),
            Display(320, 711),
            Display(480, 854),
            Display(720, 1600),
            Display(1000, 1000),
            Display(1080, 2400),
            Display(1440, 3200),
            Display(1600, 2560),
        )

    @Test
    fun aTouchAtACellIsAimedAtOneWholePixelOfTheCellNearestItsMiddle() {
        val aims =
            listOf(
                DisplayGeometry(720, 1600).toPixel(Target.Point(49, 450)),
                DisplayGeometry(720, 1600).toPixel(Target.Point(999, 0)),
                DisplayGeometry(320, 711).toPixel(Target.Point(139, 425)),
                DisplayGeometry(1080, 2400).toPixel(Target.Point(401, 430)),
                DisplayGeometry(64, 2400).toPixel(Target.Point(23, 999)),
            )
        assertEquals(
            listOf(
                PixelPoint(35f, 720f),
                PixelPoint(719f, 0f),
                PixelPoint(44f, 302f),
                PixelPoint(434f, 1033f),
                PixelPoint(1f, 2398f),
            ),
            aims,
        )
    }

    @Test
    fun theDownsSentAreTheHelpersRoundedPixelsAndTheGesturesPointKeptOnTheDisplay() =
        runTest {
            val cells = listOf(Target.Point(49, 450), Target.Point(999, 999), Target.Point(48, 0))
            val geometry = DisplayGeometry(720, 1600)
            assertEquals(
                listOf(35 to 720, 719 to 1599, 35 to 0),
                cells.map { helperDown(geometry, it) },
            )
            assertEquals(
                listOf(PixelPoint(35f, 720f), PixelPoint(719f, 1599f), PixelPoint(35f, 0f)),
                cells.map { gestureDown(geometry, it) },
            )
        }

    @Test
    fun everyDownSentIsInACellThePolicyJudgesTheTouchBy() =
        runTest {
            val outside = mutableListOf<String>()
            for (display in displays) {
                val geometry = DisplayGeometry(display.width, display.height)
                for (cell in 0..999) {
                    val point = Target.Point(cell, 999 - cell)
                    val (hx, hy) = helperDown(geometry, point)
                    val gesture = gestureDown(geometry, point)
                    val downs =
                        listOf(
                            "helper" to (cellOf(hx, display.width) to cellOf(hy, display.height)),
                            "gesture" to
                                (
                                    cellOf(floor(gesture.x).toInt(), display.width) to
                                        cellOf(floor(gesture.y).toInt(), display.height)
                                ),
                        )
                    for ((path, down) in downs) {
                        val across = ScreenPixels.reach(point.x, display.width)
                        val along = ScreenPixels.reach(point.y, display.height)
                        if (down.first !in across || down.second !in along) {
                            outside +=
                                "${display.width}x${display.height} $point $path in $down, judged $across x $along"
                        }
                    }
                }
            }
            assertEquals(emptyList<String>(), outside)
        }

    /** The cell pixel [px] of an axis of [size] pixels is in, worked out here: its start over the cell width. */
    private fun cellOf(
        px: Int,
        size: Int,
    ): Int = (px.toLong() * 1000 / size).toInt().coerceIn(0, 999)

    /** The pixel the helper puts the down of a tap at [point] on, as the actuator sends it there. */
    private suspend fun helperDown(
        geometry: DisplayGeometry,
        point: Target.Point,
    ): Pair<Int, Int> {
        val helper = FakeHelperCore()
        val host = FakeHost(sizes = mapOf(BACKGROUND to Size(geometry.width, geometry.height)))
        val actuator =
            Actuator(host, SurfaceRef(BACKGROUND, SurfaceKind.AGENT), geometry, ScreenTimings(), HelperInput(helper)) {
                false
            }
        actuator.tapAt(geometry.toPixel(point), long = false, look = LastLook.NONE)
        val (xs, ys, _) = helper.strokes.single()
        return xs.first() to ys.first()
    }

    /** The point of the down of the gesture the actuator sends for a tap at [point] on the main display. */
    private suspend fun gestureDown(
        geometry: DisplayGeometry,
        point: Target.Point,
    ): PixelPoint {
        val host = FakeHost(sizes = mapOf(0 to Size(geometry.width, geometry.height)))
        val actuator = Actuator(host, SurfaceRef(0, SurfaceKind.MAIN), geometry, ScreenTimings(), null) { false }
        actuator.tapAt(geometry.toPixel(point), long = false, look = LastLook.NONE)
        return host.gestures
            .single()
            .second
            .single()
            .points
            .first()
    }
}

/** The background display the helper injects into. */
private const val BACKGROUND = 11
