@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A read of the agent display that finds no window is made again for a while, and the screen says
 * so when none shows (WP14 D7); the main display is read once. In virtual time.
 */
@RunWith(AndroidJUnit4::class)
class NoWindowReadTest {
    private val host =
        FakeHost(
            sizes =
                mapOf(
                    AGENT to Size(GEOMETRY.width, GEOMETRY.height),
                    MAIN to Size(GEOMETRY.width, GEOMETRY.height),
                ),
        )

    /** The test's clock, set by [port]. */
    private var now: () -> Long = { 0 }

    /** Until when (test time, exclusive) each display shows no window. */
    private val emptyUntil = HashMap<Int, Long>()

    /** When each display's windows were read. */
    private val reads = HashMap<Int, MutableList<Long>>()

    /** [host], whose displays show no window until [emptyUntil], each read of them recorded in [reads]. */
    private val emptying =
        object : ScreenHost by host {
            override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
                val at = now()
                reads.getOrPut(displayId) { ArrayList() } += at
                return if (at < emptyUntil[displayId] ?: 0) emptyList() else host.windowsOn(displayId)
            }
        }

    /** Strokes it is asked for run [onStroke] and are injected. */
    private val injector =
        object : InputInjector {
            var onStroke: () -> Unit = {}

            override suspend fun stroke(
                displayId: Int,
                stroke: Stroke,
            ): Boolean {
                onStroke()
                return true
            }

            override suspend fun key(
                displayId: Int,
                key: SystemKey,
            ): Boolean = true
        }

    private fun TestScope.port(
        kind: SurfaceKind,
        timings: ScreenTimings = TIMINGS,
    ): AndroidScreen {
        now = { testScheduler.currentTime }
        val displayId = if (kind == SurfaceKind.AGENT) AGENT else MAIN
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, APP).with(button("Inbox", Rect(0, 0, 500, 100)))
        host.windows += displayId to listOf(window(root, id = 1, layer = 1, displayId = displayId))
        return AndroidScreen(
            surface = SurfaceRef(displayId, kind),
            connection = { emptying },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(timings, injector = injector, io = StandardTestDispatcher(testScheduler)),
        )
    }

    private fun ScreenSnapshot.shown(): String = "${elements.map { it.name }} ${flags.sorted()}"

    @Test
    fun aWindowThatShowsWhileTheAgentDisplayIsReadAgainIsTheScreen() =
        runTest {
            val screen = port(SurfaceKind.AGENT)
            emptyUntil[AGENT] = 3 * POLL_MS

            val snapshot = screen.snapshot()

            assertEquals("[Inbox] []", snapshot.shown())
            assertEquals(listOf(0L, POLL_MS, 2 * POLL_MS, 3 * POLL_MS), reads[AGENT])
        }

    @Test
    fun anAgentDisplayWithoutAWindowToTheEndOfTheWaitSaysSo() =
        runTest {
            val screen = port(SurfaceKind.AGENT)
            emptyUntil[AGENT] = Long.MAX_VALUE

            val snapshot = screen.snapshot()

            assertEquals("[] [NO_WINDOW]", snapshot.shown())
            // The last wait is cut to end at the deadline.
            assertEquals(listOf(0L, POLL_MS, 2 * POLL_MS, 3 * POLL_MS, WAIT_MS), reads[AGENT])
        }

    @Test
    fun theMainDisplayWithoutAWindowIsReadOnce() =
        runTest {
            val screen = port(SurfaceKind.MAIN)
            emptyUntil[MAIN] = Long.MAX_VALUE

            val snapshot = screen.snapshot()

            assertEquals("[] []", snapshot.shown())
            assertEquals(listOf(0L), reads[MAIN])
        }

    @Test
    fun theReadAfterAnActionOnTheAgentDisplayWaitsForAWindowAndSaysWhenNoneShows() =
        runTest {
            val results = ArrayList<String>()
            for ((name, empty) in listOf("a window back after 1 s" to 1_000L, "no window back" to Long.MAX_VALUE)) {
                val screen = port(SurfaceKind.AGENT)
                injector.onStroke = {
                    emptyUntil[AGENT] = if (empty == Long.MAX_VALUE) empty else testScheduler.currentTime + empty
                    // An event right after the tap, so the display settles after the quiet time.
                    host.flow.tryEmit(contentChanged().copy(displayId = AGENT))
                }
                val outcome = screen.act(UiAction.Tap(Target.Point(500, 500)), null)
                results += "$name: ${outcome.after?.shown()}"
                emptyUntil.remove(AGENT)
            }

            assertEquals(listOf("a window back after 1 s: [Inbox] []", "no window back: [] [NO_WINDOW]"), results)
        }

    @Test
    fun aLaunchIsOpenedWhenTheReadAgainFindsItsAppOnTop() =
        runTest {
            // WP14 D PR1 r1 B3: no event while the app comes up, so the wait for it ends without it;
            // the read after the settle finds no window, the next one finds what [shows] has.
            val timings = TIMINGS.copy(launchWaitMs = 1_000)
            val firstReadAfter = timings.launchWaitMs + timings.settleCapMs
            val ended =
                listOf("the app" to APP, "another app" to OTHER, "no window" to null).map { (name, shows) ->
                    val screen = port(SurfaceKind.AGENT, timings)
                    if (shows == OTHER) {
                        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER)
                        host.windows += AGENT to listOf(window(root, id = 2, layer = 1, displayId = AGENT))
                    }
                    val until = testScheduler.currentTime + firstReadAfter + POLL_MS
                    emptyUntil[AGENT] = if (shows == null) Long.MAX_VALUE else until
                    val outcome = screen.launch(LaunchTarget.App(APP))
                    val status = outcome.status
                    val described = if (status is ActionOutcome.Status.Failed) "failed: ${status.reason}" else "$status"
                    "$name: $described; after ${outcome.after?.pkg} ${outcome.after?.flags}"
                }

            assertEquals(
                listOf(
                    "the app: Ok; after $APP []",
                    "another app: failed: $APP did not come to the front within 1000 ms; after $OTHER []",
                    "no window: failed: $APP did not come to the front within 1000 ms; after null [NO_WINDOW]",
                ),
                ended,
            )
        }

    @Test
    fun theWaitsAreCheckedWhenTheTimingsAreMade() {
        val made =
            listOf(
                "within the bound" to { ScreenTimings(noWindowWaitMs = MAX_NO_WINDOW_WAIT_MS, noWindowPollMs = 1) },
                "longer than the bound" to { ScreenTimings(noWindowWaitMs = MAX_NO_WINDOW_WAIT_MS + 1) },
                "a poll as long as the wait" to { ScreenTimings(noWindowWaitMs = 100, noWindowPollMs = 100) },
                "no poll" to { ScreenTimings(noWindowPollMs = 0) },
                "no wait" to { ScreenTimings(noWindowWaitMs = 0) },
            ).map { (name, make) -> "$name: ${runCatching(make).exceptionOrNull()?.message ?: "made"}" }

        assertEquals(
            listOf(
                "within the bound: made",
                "longer than the bound: noWindowWaitMs must be at most 5000, got 5001",
                "a poll as long as the wait: noWindowPollMs (100) must be shorter than noWindowWaitMs (100)",
                "no poll: ScreenTimings must be positive: {noWindowPollMs=0}",
                "no wait: ScreenTimings must be positive: {noWindowWaitMs=0}",
            ),
            made,
        )
    }

    private companion object {
        const val AGENT = 11
        const val MAIN = 0
        const val POLL_MS = 300L
        const val WAIT_MS = 1_000L
        const val OTHER = "com.other"

        /** Reads every 300 ms for 1 s: the last wait is cut to 100 ms. */
        val TIMINGS = ScreenTimings(noWindowWaitMs = WAIT_MS, noWindowPollMs = POLL_MS)
    }
}
