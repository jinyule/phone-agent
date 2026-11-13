package dev.phoneagent.app.debug

import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.UiElement
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the input self-check names when no row starts with `--row` (WP14 r1 B-S9). */
class SurfaceScreenChecksTest {
    private val box = Bounds(0, 0, 10, 10)

    private fun element(
        ref: String,
        name: String?,
        clickable: Boolean = false,
        parent: String? = null,
    ) = UiElement(
        ref = ElementRef(ref),
        role = if (clickable) ElementRole.BUTTON else ElementRole.TEXT,
        name = name,
        bounds = box,
        states = if (clickable) setOf(ElementState.CLICKABLE) else emptySet(),
        parent = parent?.let(::ElementRef),
    )

    @Test
    fun theNamesInClickableRowsAreListedInScreenOrder() {
        val elements =
            listOf(
                element("e1", "Settings"),
                element("e2", null, clickable = true),
                element("e3", null, parent = "e2"),
                element("e4", "网络和互联网", parent = "e3"),
                element("e5", "WLAN", parent = "e3"),
                element("e6", "Search", clickable = true),
                element("e7", "Search", clickable = true),
                element("e8", "Footer text"),
            )

        assertEquals(listOf("网络和互联网", "WLAN", "Search"), clickableNames(elements))
    }
}
