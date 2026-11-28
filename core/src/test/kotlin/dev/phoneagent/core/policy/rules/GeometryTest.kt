package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.rules.Fx.box
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A point is in a box with its edges; two boxes meet when they share a cell, edges included. */
class GeometryTest {
    private val b = box(100, 200, 300, 400)

    @Test
    fun `a point is in a box up to its edges on each side`() {
        assertEquals(
            listOf(true, true, true, false, false, false, false),
            listOf(100 to 200, 300 to 400, 200 to 300, 99 to 300, 301 to 300, 200 to 199, 200 to 401).map { (x, y) ->
                Geometry.contains(b, x, y)
            },
        )
    }

    @Test
    fun `two boxes meet when they share a cell, and not when one is past the other on either side`() {
        assertEquals(
            listOf(true, true, true, false, false, false, false),
            listOf(
                box(300, 400, 500, 600),
                box(0, 0, 100, 200),
                box(150, 250, 160, 260),
                box(301, 200, 400, 400),
                box(0, 200, 99, 400),
                box(100, 401, 300, 500),
                box(100, 0, 300, 199),
            ).map { Geometry.meet(b, it) },
        )
    }

    @Test
    fun `the cell of a point is a region of that cell alone`() {
        assertEquals(box(7, 9, 7, 9), Geometry.cell(Aim.Point(7, 9)))
    }
}
