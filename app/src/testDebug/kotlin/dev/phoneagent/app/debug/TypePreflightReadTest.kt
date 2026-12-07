package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.log
import dev.phoneagent.app.adapters.screen.mainPort
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/** Where the twin of the search field shows, under it. */
private val UNDER = Rect(0, 250, 1000, 350)

/** When the search page comes up after the click on the search bar. */
private const val PAGE_AFTER_MS = 100L

/** How the read back fails when the typed field's view id was another field's too before the typing. */
private val SHARED_BEFORE = Regex(" view id search_src_text was on 2 text fields of window 2 before the typing$")

/**
 * The type step reads back by view id only a field whose view id no other field of the window had
 * in the read just before the typing, that read's fields counted whether they showed or not; when
 * that read refused the typing, nothing is read back.
 */
@RunWith(AndroidJUnit4::class)
class TypePreflightReadTest {
    /** A field of the search page with the search field's view id, under it, showing the text already. */
    private fun TypeStepBench.twin(): AccessibilityNodeInfo =
        field(SEARCH_PKG).apply {
            viewIdResourceName = searchField.viewIdResourceName
            setBoundsInScreen(UNDER)
            text = "wifi"
        }

    /** Window 2 of the search page with [nodes]. */
    private fun TypeStepBench.showInThePage(vararg nodes: AccessibilityNodeInfo) {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(*nodes)
        host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
    }

    /** Once [searchField] is typed into, [twin] shows, alone in the page, where it was. */
    private fun TypeStepBench.typingLeaves(
        scope: TestScope,
        twin: AccessibilityNodeInfo,
    ) {
        searchField.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                twin.isVisibleToUser = true
                scope.launch { page(twin, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2) }
            }
            true
        }
    }

    @Test
    fun aFieldOfTheTypedOnesViewIdThatDidNotShowBeforeTheTypingIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val twin = bench.twin().apply { isVisibleToUser = false }
            bench.typingLeaves(this, twin)
            val lines =
                bench.typeStep {
                    delay(PAGE_AFTER_MS)
                    bench.searchPage()
                    bench.showInThePage(bench.searchField, twin)
                }

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(emptyList<String>(), twin.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), SHARED_BEFORE.containsMatchIn(readBack))
        }

    @Test
    fun aFieldOfTheTypedOnesViewIdThatCameAfterThePageWasFoundIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val twin = bench.twin()
            bench.typingLeaves(this, twin)
            bench.clickBrings {
                delay(PAGE_AFTER_MS)
                bench.searchPage()
            }
            // The read after the one the page was found in (the read just before the typing)
            // shows the twin beside the search field.
            var found = false
            var twinShown = false
            bench.host.onWindows = {
                if (found && !twinShown) {
                    twinShown = true
                    bench.showInThePage(bench.searchField, twin)
                }
            }
            val steps = SelfCheckSteps()
            val port = mainPort(bench.host, bench.system)
            try {
                SurfaceScreenChecks.type(port, steps, "wifi") {
                    found = true
                    bench.host
                }
            } finally {
                port.close()
            }

            assertTrue("the twin came", twinShown)
            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(emptyList<String>(), twin.sent())
            val lines = steps.lines()
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), SHARED_BEFORE.containsMatchIn(readBack))
        }

    @Test
    fun aFieldOfTheTypedOnesViewIdThatTakesItsPlaceIsNoReadBackByItsRef() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val twin = bench.twin().apply { isVisibleToUser = false }
            // Once the field is typed into, the twin shows alone where the field was: the same
            // element as far as the refs go, so it gets the field's ref.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    twin.isVisibleToUser = true
                    twin.setBoundsInScreen(Rect().also(bench.searchField::getBoundsInScreen))
                    launch { bench.page(twin, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2) }
                }
                true
            }
            val lines =
                bench.typeStep {
                    delay(PAGE_AFTER_MS)
                    bench.searchPage()
                    bench.showInThePage(bench.searchField, twin)
                }

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(emptyList<String>(), twin.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), SHARED_BEFORE.containsMatchIn(readBack))
        }

    @Test
    fun aFieldWhoseViewIdsBeforeTheTypingAreNotKnownIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            bench.searchPage()
            val port = mainPort(bench.host, bench.system)
            try {
                val pages = SearchPages(port) { bench.host }
                val page = port.snapshot()
                val field = requireNotNull(pages.fieldOf(page)) { "the search field" }
                assertEquals("search_src_text", field.viewId)
                assertEquals(1, field.sharing)
                val after = port.snapshot()
                assertEquals("by ref", pages.readBack(after, field).second)
                // The read before the typing is no longer kept: how many fields had the view id is not known.
                val unknown = SearchField(field.element, field.window, field.viewId, sharing = null)

                val (read, which) = pages.readBack(after, unknown)

                assertNull(read)
                assertEquals(
                    "which text fields of window 2 had view id search_src_text before the typing is not known",
                    which,
                )
            } finally {
                port.close()
            }
        }

    @Test
    fun aFieldThatCameBackAfterTheReadBeforeTheTypingRefusedItIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            bench.searchField.text = "wifi"
            bench.clickBrings {
                delay(PAGE_AFTER_MS)
                bench.searchPage()
            }
            // The read after the one the page was found in (the read just before the typing) shows
            // another app's page; the reads after it show the search page again, with its field
            // showing the text.
            var found = false
            var reads = 0
            bench.host.onWindows = {
                if (found && ++reads == 1) {
                    val search = bench.host.windows
                    val other = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER_PKG).with(bench.otherField)
                    bench.host.windows = mapOf(0 to listOf(window(other, id = 3, layer = 3)))
                    bench.host.onWindows = { bench.host.windows = search }
                }
            }
            val steps = SelfCheckSteps()
            val port = mainPort(bench.host, bench.system)
            try {
                SurfaceScreenChecks.type(port, steps, "wifi") {
                    found = true
                    bench.host
                }
            } finally {
                port.close()
            }

            assertEquals(emptyList<String>(), bench.searchField.sent())
            assertEquals(emptyList<String>(), bench.otherField.sent())
            val lines = steps.lines()
            assertTrue(lines.toString(), lines.any { it.startsWith("type: FAILED the search field left window 2:") })
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), readBack.endsWith("; no field was typed into"))
        }
}
