package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ScreenSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Nested views alike but for being enabled are both kept; when the inner one becomes like the
 * outer one, the read keeps the outer one only, and when they differ again the inner one is kept
 * anew. Its earlier ref is retired, never given to the outer one, which keeps its own throughout,
 * as does every other element told apart.
 */
@RunWith(AndroidJUnit4::class)
class TwinRefsTest {
    private val host = FakeHost()

    private fun twins(innerEnabled: Boolean): AccessibilityNodeInfo {
        val box = Rect(0, 400, 1000, 500)
        val twin = { id: String, enabled: Boolean ->
            node("android.widget.Button", box) {
                text = "Delete"
                viewIdResourceName = "$APP:id/$id"
                isClickable = true
                isEnabled = enabled
            }
        }
        return twin("outer", true).with(twin("inner", innerEnabled))
    }

    private fun ScreenSnapshot.refs(): Map<String?, String> = elements.associate { it.resourceId to it.ref.value }

    @Test
    fun joiningAndSeparatingTwinsRetiresOnlyTheInnerRef() =
        runTest {
            val port = mainPort(host)
            val title = { node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Inbox" } }
            val screens =
                listOf(false, true, false).map { innerEnabled ->
                    host.show(title(), twins(innerEnabled))
                    port.snapshot().refs()
                }
            val (apart, joined, again) = screens

            assertEquals(
                listOf(
                    setOf(null, "outer", "inner"),
                    setOf(null, "outer"),
                    setOf(null, "outer", "inner"),
                ),
                screens.map {
                    it.keys
                },
            )
            assertEquals("the title keeps its ref", List(3) { apart.getValue(null) }, screens.map { it.getValue(null) })
            assertEquals(
                "the outer one keeps its ref",
                List(3) { apart.getValue("outer") },
                screens.map { it.getValue("outer") },
            )
            assertTrue("the inner one's ref goes to nothing while joined", apart.getValue("inner") !in joined.values)
            assertTrue("kept anew, the inner one has a new ref", again.getValue("inner") !in apart.values)
        }
}
