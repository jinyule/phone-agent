package dev.phoneagent.app.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.OWN
import dev.phoneagent.app.adapters.screen.mainPort
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/** When the search page comes up after the click on the search bar. */
private const val PAGE_AFTER_MS = 100L

/**
 * The read just before the typing still shows the search field, but the port types nothing: it
 * answers that the field is stale or refuses it. The field already shows the text, yet nothing is
 * read back, as nothing was typed.
 */
@RunWith(AndroidJUnit4::class)
class TypeNotMadeTest {
    /**
     * Runs the type step of "wifi" with the search field already showing it; the port's own read
     * before the typing (the second read after the page was found) runs [portRead] instead of
     * showing the page, and every read after it shows the page again. The step's lines.
     */
    private suspend fun TestScope.typeWhenThePortReads(
        bench: TypeStepBench,
        portRead: TypeStepBench.() -> Unit,
    ): List<String> =
        with(bench) {
            searchField.text = "wifi"
            clickBrings {
                delay(PAGE_AFTER_MS)
                searchPage()
            }
            var found = false
            var reads = 0
            host.onWindows = {
                if (found && ++reads == 2) {
                    val search = host.windows
                    portRead()
                    host.onWindows = {
                        searchField.packageName = SEARCH_PKG
                        host.windows = search
                    }
                }
            }
            val steps = SelfCheckSteps()
            val port = this@typeWhenThePortReads.mainPort(host, system)
            try {
                SurfaceScreenChecks.type(port, steps, "wifi") {
                    found = true
                    host
                }
            } finally {
                port.close()
            }
            steps.lines()
        }

    private fun assertNothingReadBack(
        bench: TypeStepBench,
        lines: List<String>,
        status: String,
    ) {
        assertEquals(lines.toString(), emptyList<String>(), bench.searchField.sent())
        assertEquals(lines.toString(), emptyList<String>(), bench.otherField.sent())
        assertTrue(lines.toString(), lines.any { it.startsWith("type: FAILED status=$status") })
        val readBack = lines.single { it.startsWith("read back: ") }
        assertTrue(lines.toString(), readBack.startsWith("read back: FAILED field value null "))
        assertTrue(lines.toString(), readBack.endsWith("; no field was typed into"))
    }

    @Test
    fun aFieldThePortFoundStaleIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val lines =
                typeWhenThePortReads(bench) {
                    val other = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER_PKG).with(otherField)
                    host.windows = mapOf(0 to listOf(window(other, id = 3, layer = 3)))
                }

            assertNothingReadBack(bench, lines, "StaleRef")
        }

    @Test
    fun aFieldThePortRefusedIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            // The field the port finds again says it is this app's own: the port refuses to type.
            val lines = typeWhenThePortReads(bench) { searchField.packageName = OWN }

            assertNothingReadBack(bench, lines, "Refused")
        }
}
