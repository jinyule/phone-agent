package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.log
import dev.phoneagent.app.adapters.screen.mainPort
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.show
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val SEARCH_PKG = "com.google.android.settings.intelligence"

/**
 * The type step waits for the search page, which another app brings up and which may come after
 * the tap has settled. The fake field never shows what was typed (Robolectric hands out copies),
 * so these cells check that the text was sent to the search page's field, not that it reads back.
 */
@RunWith(AndroidJUnit4::class)
class TypeStepTest {
    private val host = FakeHost()
    private val searchField =
        node("android.widget.EditText", Rect(0, 100, 1000, 200), SEARCH_PKG) {
            isEditable = true
            isFocusable = true
        }

    /**
     * Settings with a search bar; clicking it sends VIEW_CLICKED at once and shows the search page
     * [startMs] later, or never when [startMs] is `null`.
     */
    private fun TestScope.settings(startMs: Long?) {
        val bar = button("Search settings", Rect(0, 200, 1000, 300), SETTINGS)
        val row = button("Network & internet", Rect(0, 400, 1000, 500), SETTINGS)
        host.show(bar, row, pkg = SETTINGS)
        bar.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                launch {
                    host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_VIEW_CLICKED, SETTINGS, null, 1))
                    if (startMs != null) {
                        delay(startMs)
                        showSearchPage()
                    }
                }
            }
            true
        }
    }

    private suspend fun showSearchPage() {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(searchField)
        host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 2))
        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, SEARCH_PKG, "$SEARCH_PKG.Search", 2))
    }

    private val sentToTheField: List<String>
        get() =
            searchField.log.actions
                .filter { it.first == AccessibilityNodeInfo.ACTION_SET_TEXT }
                .map {
                    it.second
                        ?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                        .toString()
                }

    private suspend fun TestScope.typeStep(startMs: Long?): List<String> {
        settings(startMs)
        val steps = SelfCheckSteps()
        SurfaceScreenChecks.type(mainPort(host), steps, "wifi")
        return steps.lines()
    }

    @Test
    fun aSearchPageThatComesUpQuicklyIsTypedInto() =
        runTest {
            val lines = typeStep(startMs = 100)

            assertEquals(listOf("wifi"), sentToTheField)
            assertTrue(lines.toString(), lines.first().startsWith("tap search: status=Ok "))
            assertTrue(lines.toString(), lines.first().contains("; text field after "))
        }

    @Test
    fun aSearchPageThatComesUpAfterTheTapSettledIsWaitedFor() =
        runTest {
            // As on the emulator: the page was drawn 1228 ms after the tap.
            val lines = typeStep(startMs = 1_228)

            assertEquals(lines.toString(), listOf("wifi"), sentToTheField)
            assertTrue(lines.toString(), lines.first().contains("; text field after "))
            assertTrue(lines.toString(), lines[1].startsWith("type: ") && "pkg=$SEARCH_PKG " in lines[1])
        }

    @Test
    fun aSearchPageAFewSecondsLateIsStillWaitedFor() =
        runTest {
            val lines = typeStep(startMs = 4_000)

            assertEquals(lines.toString(), listOf("wifi"), sentToTheField)
        }

    @Test
    fun withoutASearchPageTheStepFailsAndNotesTheTap() =
        runTest {
            val lines = typeStep(startMs = null)

            assertTrue(sentToTheField.isEmpty())
            assertTrue(
                lines.toString(),
                lines[0].startsWith("tap search: status=Ok effect=NO_CHANGE after=screen ") &&
                    Regex("; no text field after \\d+ ms$") in lines[0],
            )
            assertTrue(lines.toString(), lines[1].startsWith("type: FAILED screen ") && "pkg=$SETTINGS " in lines[1])
            assertEquals("FAIL: type, read back", lines.last())
        }
}
