package dev.phoneagent.app.debug

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the input self-check names when no row starts with `--row`, and what it takes for a page opened. */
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

    private fun screen(
        id: String,
        pkg: String,
        activity: String?,
        vararg names: String,
    ) = ScreenSnapshot(
        id = SnapshotId(id),
        surface = SurfaceRef(0, SurfaceKind.MAIN),
        pkg = pkg,
        activity = activity,
        elements = names.mapIndexed { i, name -> element("e${i + 1}", name, clickable = true) },
        ocr = null,
        quality = TreeQuality.GOOD,
        flags = emptySet(),
        fingerprint = id,
    )

    @Test
    fun aPageIsOpenedWhenThePackageOrWhatTheScreenShowsChangedWhateverActivityTheyName() {
        val settings = "com.android.settings"
        val list = screen("s1", settings, null, "网络和互联网", "WLAN")
        val renumbered = list.elements.map { it.copy(ref = ElementRef("${it.ref.value}0")) }
        val opened =
            listOf(
                // The page opened has not said its activity yet, nor had the list.
                screen("s2", settings, null, "WLAN", "使用 WLAN"),
                screen("s3", "com.example.app", null, "网络和互联网", "WLAN"),
                // Only the activity named differs: the same page.
                screen("s4", settings, "$settings.SubSettings", "网络和互联网", "WLAN"),
                // The same page with other refs.
                list.copy(id = SnapshotId("s5"), elements = renumbered),
                null,
            )

        assertEquals(listOf(true, true, false, false, false), opened.map { openedAnotherPage(list, it) })
    }
}
