package dev.phoneagent.core.ports

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows

/**
 * A cell is aimed at one whole pixel: the one its center lies in, or the nearest one of the cell
 * when that one is not in it, or, with none in it, the one its center lies in; a pixel is in the
 * cell its start falls in; and a touch at a cell may go down in the cells of the pixels its center
 * rounds to and lies in. The values are worked out by hand from the sizes, not by the mapping.
 */
class ScreenPixelsTest {
    @Test
    fun `a cell is aimed at the pixel its center lies in, kept in the cell when the cell holds a pixel`() {
        // Centers 0.36, 35.64, 36.36, 719.64, 44.64, 433.62, 720.72, 1.504 and 63.968 px. Cells 49
        // of 720 (35.28 to 36.0 px), 999 of 720, 139 of 320, 23 and 999 of 64 hold no pixel start;
        // cell 401 of 1080 holds pixel 434 only, past the one its center lies in.
        assertEquals(
            listOf(0, 35, 36, 719, 44, 434, 720, 1, 63),
            listOf(
                0 to 720,
                49 to 720,
                50 to 720,
                999 to 720,
                139 to 320,
                401 to 1080,
                500 to 1440,
                23 to 64,
                999 to 64,
            ).map { (cell, size) -> ScreenPixels.aim(cell, size) },
        )
    }

    @Test
    fun `a pixel is in the cell its start falls in, and one off the axis in the cell at its end`() {
        assertEquals(
            listOf(0, 48, 50, 998, 140, 400, 401, 999, 0, 999, 999),
            listOf(
                0 to 720,
                35 to 720,
                36 to 720,
                719 to 720,
                45 to 320,
                433 to 1080,
                434 to 1080,
                2399 to 2400,
                -1 to 720,
                720 to 720,
                1_000_000 to 64,
            ).map { (px, size) -> ScreenPixels.cellOf(px, size) },
        )
    }

    @Test
    fun `a touch may go down in the cells of the pixel its center rounds to and of the one it lies in`() {
        assertAll(
            // 35.64 px: rounded 36 (cell 50), within 35 (cell 48), where it is made.
            { assertEquals(48..50, ScreenPixels.reach(49, 720)) },
            { assertEquals(47..48, ScreenPixels.reach(48, 720)) },
            { assertEquals(47..47, ScreenPixels.reach(47, 720)) },
            // 44.64 px: 45 is cell 140, 44 is cell 137.
            { assertEquals(137..140, ScreenPixels.reach(139, 320)) },
            // 433.62 px: both pixels are in cell 400 or 401; it is made at 434, cell 401.
            { assertEquals(400..401, ScreenPixels.reach(401, 1080)) },
            { assertEquals(500..500, ScreenPixels.reach(500, 1440)) },
            { assertEquals(499..499, ScreenPixels.reach(499, 1600)) },
            // 1.504 px on 64: pixel 1 is cell 15, pixel 2 is cell 31.
            { assertEquals(15..31, ScreenPixels.reach(23, 64)) },
            // On 240 px, 0.6 px rounds to pixel 1, cell 4.
            { assertEquals(0..4, ScreenPixels.reach(2, 240)) },
        )
    }

    @Test
    fun `a center past the last pixel is kept at it before it is rounded`() {
        // 719.64 px is kept at 719, cell 998; 63.968 px at 63, cell 984; the cell itself is 999.
        // 63.52 px on 64 and 239.64 px on 240 would round to the pixel past the display, and are
        // kept at 63 (cell 984) and 239 (cell 995), so the cells after the one aimed at are not.
        assertEquals(
            listOf(998..999, 984..999, 984..992, 995..998, 0..0),
            listOf(999 to 720, 999 to 64, 992 to 64, 998 to 240, 0 to 64).map { (cell, size) ->
                ScreenPixels.reach(cell, size)
            },
        )
    }

    @Test
    fun `a region is the reach on each axis of the display, or so many cells either way of an unknown one`() {
        val touch = TouchSurface(720, 64, 8, 400)
        assertAll(
            // Across 720 px: 48..50 from cell 49; down 64 px: 15..31 from cell 23.
            { assertEquals(Bounds(48, 15, 50, 31), ScreenPixels.region(49, 23, touch, unknownCells = 4)) },
            { assertEquals(Bounds(45, 19, 53, 27), ScreenPixels.region(49, 23, null, unknownCells = 4)) },
            // Kept within the grid at both ends.
            { assertEquals(Bounds(0, 996, 3, 999), ScreenPixels.region(1, 998, null, unknownCells = 2)) },
            { assertEquals(Bounds(500, 500, 500, 500), ScreenPixels.region(500, 500, null, unknownCells = 0)) },
        )
        val negative = assertThrows<IllegalArgumentException> { ScreenPixels.region(1, 1, null, unknownCells = -1) }
        assertEquals("unknownCells must be >= 0, got -1", negative.message)
    }
}
