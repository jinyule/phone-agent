package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** [AndroidScreen.resourceIdOf] gives an element's view id as the read that found it had it. */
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

            assertEquals("search_src_text", port.resourceIdOf(screen.id, field))
            assertNull("no view id", port.resourceIdOf(screen.id, row))
            assertNull("not a snapshot of the port", port.resourceIdOf(SnapshotId("s9"), field))
            search.viewIdResourceName = "$APP:id/query"
            assertEquals("as read, not as now", "search_src_text", port.resourceIdOf(screen.id, field))
        }
}
