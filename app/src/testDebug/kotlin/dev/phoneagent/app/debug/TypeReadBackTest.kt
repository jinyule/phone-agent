package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.log
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/** Where, above the search field, another field of the same window shows. */
private val ABOVE = Rect(0, 20, 1000, 90)

/** How the read back fails with two fields of the typed one's view id. */
private val FIELDS_TWO = Regex(" shows 2 text fields: none is e[0-9]+, 2 have view id search_src_text$")

/** How the read back fails with one field, without a view id, under a new ref. */
private val FIELDS_ONE = Regex(" shows 1 text fields: none is e[0-9]+, 0 have view id null$")

/** How the read back fails when the typed field's view id was another field's too before the typing. */
private val SHARED_BEFORE = Regex(" view id search_src_text was on 2 text fields of window 2 before the typing$")

/** How the tap search line names the chosen field's view id. */
private val SAYS_VIEW_ID = Regex("; search field after [0-9]+ ms [(]view id search_src_text[)]$")

/** Where a clear button shows beside the search field. */
private val CLEAR = Rect(900, 100, 1000, 200)

/**
 * The type step reads back the field it typed into ([TypeStepBench]): by its ref, else by its view
 * id when that is the only field of the window with it, now and in the read just before the
 * typing. Another field of the same window, one that shows the text or one that does not, is not
 * taken for it.
 */
@RunWith(AndroidJUnit4::class)
class TypeReadBackTest {
    @Test
    fun anotherFieldOfTheWindowThatShowsTheTextIsNotTheReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val another = bench.anotherSearchField().apply { text = "wifi" }
            // The typing lands, then the window shows another field in place of the typed one,
            // one that happens to show the same text.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    launch { bench.page(another, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2) }
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(emptyList<String>(), another.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
        }

    @Test
    fun anotherFieldAboveTheTypedOneThatShowsTheTextIsNotTheReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            // The typing does not land; the window then shows, above the typed field, another
            // field that happens to show the same text.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.showAboveTheField(bench.anotherSearchField().apply { text = "wifi" })
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(null, bench.searchField.text)
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
        }

    @Test
    fun anEmptyFieldAboveTheTypedOneIsNotTheReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            // The typing lands; the window then shows an empty field above the typed one.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.searchField.text = "wifi"
                    bench.showAboveTheField(bench.anotherSearchField())
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: ok field value wifi "))
        }

    @Test
    fun twoFieldsWithTheTypedOnesViewIdAreNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            // The typing lands, the field comes back under a new ref (a button came up beside
            // it), and another field of the window has the same view id.
            val twin = bench.field(SEARCH_PKG).apply { viewIdResourceName = bench.searchField.viewIdResourceName }
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.searchField.text = "wifi"
                    bench.showAboveTheField(twin, button("Clear", CLEAR, SEARCH_PKG))
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), FIELDS_TWO.containsMatchIn(readBack))
        }

    @Test
    fun aFieldWithoutAViewIdThatCameBackUnderANewRefIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            bench.searchField.viewIdResourceName = null
            // The typing lands and a button comes up beside the field: it comes back under a new
            // ref, and nothing else tells it is the field typed into.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.searchField.text = "wifi"
                    bench.showAboveTheField(button("Clear", CLEAR, SEARCH_PKG))
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), FIELDS_ONE.containsMatchIn(readBack))
            assertTrue(lines.toString(), lines[0].endsWith(" (view id null)"))
        }

    @Test
    fun theTapSearchLineSaysTheFieldsViewId() =
        runTest(timeout = 10.seconds) {
            val lines = TypeStepBench(this).searchPageAfter(100)

            assertTrue(lines.toString(), SAYS_VIEW_ID.containsMatchIn(lines[0]))
        }

    @Test
    fun aFieldThatSharedTheTypedOnesViewIdBeforeTheTypingIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val twin =
                bench.field(SEARCH_PKG).apply {
                    viewIdResourceName = bench.searchField.viewIdResourceName
                    setBoundsInScreen(Rect(0, 250, 1000, 350))
                    text = "wifi"
                }
            // The page shows two fields of one view id, the second showing the text already; the
            // first is typed into and goes, the second stays, the only one of that view id now.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    launch { bench.page(twin, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2) }
                }
                true
            }
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.searchPage()
                    val root =
                        node(
                            "android.widget.FrameLayout",
                            GEOMETRY.pixels,
                            SEARCH_PKG,
                        ).with(bench.searchField, twin)
                    bench.host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
                }

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(emptyList<String>(), twin.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), SHARED_BEFORE.containsMatchIn(readBack))
        }

    @Test
    fun theFieldUnderAnotherAppsPageIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            // The typing lands, then another app's page comes up over the search page, whose
            // window and field are still there under it.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.searchField.text = "wifi"
                    val other = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER_PKG).with(bench.otherField)
                    bench.host.windows =
                        mapOf(0 to listOf(window(other, id = 3, layer = 3)) + bench.host.windows.getValue(0))
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), readBack.endsWith("; not the search page in window 2"))
        }

    /** Window 2 of the search page showing [above] over [TypeStepBench.searchField]. */
    private fun TypeStepBench.showAboveTheField(
        above: AccessibilityNodeInfo,
        vararg beside: AccessibilityNodeInfo,
    ) {
        above.setBoundsInScreen(ABOVE)
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(above, searchField, *beside)
        host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
    }
}
