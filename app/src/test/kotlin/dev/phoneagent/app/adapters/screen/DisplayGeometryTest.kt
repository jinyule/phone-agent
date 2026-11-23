package dev.phoneagent.app.adapters.screen

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DisplayGeometryTest {
    private val phone = DisplayGeometry(1280, 2856)

    @Test
    fun theWholeDisplaySpansTheWholeGrid() {
        assertEquals(Bounds(0, 0, 999, 999), phone.normalize(phone.pixels))
    }

    @Test
    fun edgesAreInclusiveOnTheGrid() {
        // Pixels 0..639 are the left half: normalized 0..499, never 500.
        assertEquals(Bounds(0, 0, 499, 499), phone.normalize(Rect(0, 0, 640, 1428)))
        assertEquals(Bounds(500, 500, 999, 999), phone.normalize(Rect(640, 1428, 1280, 2856)))
    }

    @Test
    fun clipsToTheDisplayAndDropsWhatIsOutside() {
        assertEquals(Bounds(0, 0, 499, 0), phone.normalize(Rect(-100, -50, 640, 1)))
        assertEquals(Rect(1200, 2800, 1280, 2856), phone.clip(Rect(1200, 2800, 1500, 3000)))
        assertNull(phone.normalize(Rect(0, 2856, 1280, 3000)))
        assertNull(phone.normalize(Rect(10, 10, 10, 50)))
    }

    @Test
    fun pointsMapToTheWholePixelNearestTheMiddleOfTheirCell() {
        // Across, 1.28 pixels a cell: cell 0 holds pixels 0 and 1, cell 999 pixel 1279; down, 2.856
        // a cell: cell 0 holds 0–2, cell 999 holds 2854 and 2855.
        assertEquals(PixelPoint(0f, 1f), phone.toPixel(Target.Point(0, 0)))
        assertEquals(PixelPoint(1279f, 2854f), phone.toPixel(Target.Point(999, 999)))
    }

    @Test
    fun aPointIsMadeOnAPixelOfItsOwnCellWhenItHasOne() {
        // 1.08 pixels a cell: the middle of cell 1 lies over pixel 1, which is in cell 0; the one
        // pixel of cell 1 is 2.
        assertEquals(2f, DisplayGeometry(1080, 2400).toPixel(Target.Point(1, 0)).x)
        // 0.72 pixels a cell: cell 3 holds no pixel; its middle lies over pixel 2.
        val narrow = DisplayGeometry(720, 1600)
        assertEquals(listOf(2f, 2f, 3f), listOf(2, 3, 4).map { narrow.toPixel(Target.Point(it, 0)).x })
    }

    @Test
    fun aPointLandsInsideItsOwnCell() {
        for (value in listOf(0, 1, 333, 500, 998, 999)) {
            val pixel = phone.toPixel(Target.Point(value, value))
            val cell = phone.normalize(Rect(pixel.x.toInt(), pixel.y.toInt(), pixel.x.toInt() + 1, pixel.y.toInt() + 1))
            assertEquals(Bounds(value, value, value, value), cell)
        }
    }

    @Test
    fun rejectsAnEmptyDisplay() {
        assertThrows(IllegalArgumentException::class.java) { DisplayGeometry(0, 100) }
    }
}

@RunWith(AndroidJUnit4::class)
class FrameEncoderTest {
    @Test
    fun scalesTheLongerEdgeDownToTheLimit() {
        assertEquals(Size(574, 1280), FrameEncoder.scaledSize(1280, 2856, 1280))
        assertEquals(Size(1280, 574), FrameEncoder.scaledSize(2856, 1280, 1280))
    }

    @Test
    fun neverScalesUp() {
        assertEquals(Size(640, 480), FrameEncoder.scaledSize(640, 480, 1280))
    }

    @Test
    fun keepsAtLeastOnePixel() {
        assertEquals(Size(1, 100), FrameEncoder.scaledSize(1, 5000, 100))
    }

    @Test
    fun rejectsANonPositiveLimit() {
        assertThrows(IllegalArgumentException::class.java) { FrameEncoder.scaledSize(10, 10, 0) }
    }

    @Test
    fun encodesAScaledJpegAndLeavesTheSourceToTheCaller() {
        val source = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)

        val frame = FrameEncoder.encode(source, maxEdge = 200)

        assertEquals("image/jpeg", frame.mime)
        assertEquals(100 to 200, frame.width to frame.height)
        assertEquals(false, frame.som)
        assertEquals(false, source.isRecycled)
        assertEquals(true, frame.bytes.isNotEmpty())
    }
}
