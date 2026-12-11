package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [AndroidScreen.DeviceChecks.resourceIdOf] gives an element's view id as the read that found it had it;
 * [AndroidScreen.DeviceChecks.fieldsWithResourceId] counts the text fields of a window with a view id in a read,
 * those it does not show too.
 */
@RunWith(AndroidJUnit4::class)
class ResourceIdOfTest {
    @Test
    fun anElementsViewIdIsAsItsReadFoundIt() =
        runTest {
            val host = FakeHost()
            val search =
                node("android.widget.EditText", Rect(0, 100, 1000, 200)) {
                    isEditable = true
                    viewIdResourceName = "$APP:id/search_src_text"
                }
            host.show(search, button("Network", Rect(0, 300, 1000, 400)))
            val port = mainPort(host)
            val screen = port.snapshot()
            val field = screen.elements.single { it.name == null }.ref
            val row = screen.elements.single { it.name == "Network" }.ref

            assertEquals("search_src_text", port.deviceChecks.resourceIdOf(screen.id, field))
            assertNull("no view id", port.deviceChecks.resourceIdOf(screen.id, row))
            assertNull("not a snapshot of the port", port.deviceChecks.resourceIdOf(SnapshotId("s9"), field))
            search.viewIdResourceName = "$APP:id/query"
            assertEquals("as read, not as now", "search_src_text", port.deviceChecks.resourceIdOf(screen.id, field))
        }

    @Test
    fun theFieldsOfAViewIdAreCountedInTheirWindowShownOrNot() =
        runTest {
            val host = FakeHost()

            fun field(
                id: String,
                top: Int,
                shown: Boolean = true,
            ) = node("android.widget.EditText", Rect(0, top, 1000, top + 100)) {
                isEditable = true
                isVisibleToUser = shown
                viewIdResourceName = "$APP:id/$id"
            }
            val label =
                node("android.widget.TextView", Rect(0, 700, 1000, 800)) {
                    viewIdResourceName = "$APP:id/search_src_text"
                    text = "Search"
                }
            val other =
                node(
                    "android.widget.FrameLayout",
                    GEOMETRY.pixels,
                    "com.example.other",
                ).with(field("search_src_text", 100))
            host.show(
                field("search_src_text", 100),
                field("search_src_text", 300, shown = false),
                field("query", 500),
                label,
                extra = listOf(window(other, id = 2, layer = 0)),
            )
            val port = mainPort(host)
            val screen = port.snapshot()

            assertEquals(
                1,
                screen.elements.count {
                    it.resourceId == "search_src_text" && it.window == 1 &&
                        it.name == null
                },
            )
            assertEquals(
                "the one not shown too",
                2,
                port.deviceChecks.fieldsWithResourceId(screen.id, 1, "search_src_text"),
            )
            assertEquals("another view id", 1, port.deviceChecks.fieldsWithResourceId(screen.id, 1, "query"))
            assertEquals("another window", 1, port.deviceChecks.fieldsWithResourceId(screen.id, 2, "search_src_text"))
            assertEquals("no such window", 0, port.deviceChecks.fieldsWithResourceId(screen.id, 3, "search_src_text"))
            assertNull(
                "not a snapshot of the port",
                port.deviceChecks.fieldsWithResourceId(SnapshotId("s9"), 1, "query"),
            )
        }
}
