@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemIntentKind
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * A read of the agent display that finds no window is made again for a while, and the screen says
 * so when none shows; the main display is read once. In virtual time.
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

    /** Run at each read of the windows. */
    private var onRead: () -> Unit = {}

    /** [host], whose displays show no window until [emptyUntil], each read of them recorded in [reads]. */
    private val emptying =
        object : ScreenHost by host {
            override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
                val at = now()
                reads.getOrPut(displayId) { ArrayList() } += at
                onRead()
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
        system: ScreenSystem = TestSystem(),
        connected: ScreenHost = emptying,
    ): AndroidScreen {
        now = { testScheduler.currentTime }
        val displayId = if (kind == SurfaceKind.AGENT) AGENT else MAIN
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, APP).with(button("Inbox", Rect(0, 0, 500, 100)))
        host.windows += displayId to listOf(window(root, id = 1, layer = 1, displayId = displayId))
        return AndroidScreen(
            surface = SurfaceRef(displayId, kind),
            connection = { connected },
            system = system,
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(timings, injector = injector, io = StandardTestDispatcher(testScheduler)),
        )
    }

    private fun ScreenSnapshot.shown(): String = "${elements.map { it.name }} ${flags.sorted()}"

    /** Launches that are opened once another app than the one before is on top. */
    private val byAnotherApp =
        listOf(
            "a link" to LaunchTarget.Link("https://example.test/"),
            "a dial intent" to LaunchTarget.SystemIntent(SystemIntentKind.DIAL, mapOf("number" to "5550100")),
        )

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
    fun theTimeTheReadsTakeCountsTowardsTheWait() =
        runTest {
            // Each read takes 400 ms on the uptime clock, and no virtual time.
            var spent = 0L
            onRead = { spent += 400 }
            val system =
                object : ScreenSystem by TestSystem() {
                    override fun uptimeMs(): Long = testScheduler.currentTime + spent
                }
            val screen = port(SurfaceKind.AGENT, system = system)
            emptyUntil[AGENT] = Long.MAX_VALUE

            val snapshot = screen.snapshot()

            assertEquals("[] [NO_WINDOW]", snapshot.shown())
            // 400 ms for the first read, a 300 ms pause, 400 ms for the next: past the 1 s.
            assertEquals(listOf(0L, POLL_MS), reads[AGENT])
        }

    @Test
    fun theLongestWaitTheDefaultReadDeadlineAllowsEndsWithinTheRecheck() =
        runTest {
            val longest = LoopConfig.DEFAULT_RECHECK_SCREEN_TIMEOUT_MS - NO_WINDOW_READ_MARGIN_MS
            val screen = port(SurfaceKind.AGENT, ScreenTimings(noWindowWaitMs = longest, noWindowPollMs = 1_000))
            emptyUntil[AGENT] = Long.MAX_VALUE

            val snapshot = withTimeoutOrNull(LoopConfig.DEFAULT_RECHECK_SCREEN_TIMEOUT_MS) { screen.snapshot() }

            assertEquals("[] [NO_WINDOW]", snapshot?.shown())
        }

    @Test
    fun onlyBarsAreNoWindowWhileAWindowWithoutATreeIsOne() =
        runTest {
            // A window that is no bar is a window even when its tree cannot be
            // read (root null): its page has no element, and no NO_WINDOW.
            val strip = Rect(0, 0, GEOMETRY.width, 60)
            val barRoot = node("android.widget.FrameLayout", strip, "com.android.systemui")
            val bar =
                window(barRoot, id = 7, layer = 10, type = SYSTEM, displayId = AGENT)
                    .also { shadowOf(it).setBoundsInScreen(strip) }
            val treeless = window(null, id = 3, layer = 1, displayId = AGENT)
            val ended =
                listOf("only a status bar" to bar, "an app window without a tree" to treeless)
                    .map { (name, shown) ->
                        val screen = port(SurfaceKind.AGENT)
                        host.windows += AGENT to listOf(shown)
                        reads.clear()
                        "$name: ${screen.snapshot().shown()}, ${reads[AGENT]?.size} reads"
                    }

            assertEquals(
                listOf("only a status bar: [] [NO_WINDOW], 5 reads", "an app window without a tree: [] [], 1 reads"),
                ended,
            )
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
                val outcome = screen.act(UiAction.Tap(Target.Point(500, 500)), null, judged = null)
                results += "$name: ${outcome.after?.shown()}"
                emptyUntil.remove(AGENT)
            }

            assertEquals(listOf("a window back after 1 s: [Inbox] []", "no window back: [] [NO_WINDOW]"), results)
        }

    @Test
    fun theReadAnActionIsMadeOnIsReadOnceThoughTheAgentDisplayShowsNoWindow() =
        runTest {
            val screen = port(SurfaceKind.AGENT)
            emptyUntil[AGENT] = Long.MAX_VALUE
            val asked = ArrayList<String>()

            screen.act(UiAction.Key(SystemKey.BACK), null, judged = null) { read ->
                asked += "at ${testScheduler.currentTime} after ${reads[AGENT]?.size} reads: ${read.shown()}"
                true
            }

            assertEquals(listOf("at 0 after 1 reads: [] [NO_WINDOW]"), asked)
        }

    @Test
    fun aScreenAndALaunchReadAgainAfterNoWindowSayHowTheDisplayTakesTouches() =
        runTest {
            val touch = TouchSurface(GEOMETRY.width, GEOMETRY.height, 30, 450)
            val touching =
                object : ScreenHost by emptying {
                    override fun touchOf(
                        displayId: Int,
                        size: Size,
                    ): TouchSurface = touch
                }
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
            val screen = port(SurfaceKind.AGENT, timings, connected = touching)
            emptyUntil[AGENT] = 3 * POLL_MS

            val observed = screen.snapshot()
            val observeReads = reads.remove(AGENT)?.size
            // The read after the launch's settle finds no window, the one after it the app.
            val start = testScheduler.currentTime
            val readBack = timings.launchWaitMs + timings.settleCapMs
            emptyUntil[AGENT] = start + readBack + POLL_MS
            val launched = screen.launch(LaunchTarget.App(APP))
            val launchReads = reads[AGENT].orEmpty().map { it - start }

            assertEquals(4, observeReads)
            assertEquals("the launch's last two reads", listOf(readBack, readBack + POLL_MS), launchReads.takeLast(2))
            assertEquals(ActionOutcome.Status.Ok, launched.status)
            assertEquals(APP, launched.after?.pkg)
            assertEquals(listOf(touch, touch), listOf(observed.touch, launched.after?.touch))
        }

    @Test
    fun aLaunchIsOpenedWhenTheReadAgainFindsItsAppOnTop() =
        runTest {
            // No event while the app comes up, so the wait for it ends without it;
            // the read after the settle finds no window, the next one finds what [shows] has.
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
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
                    "another app: failed: $APP did not come to the front within 1000 ms; $OTHER is on top; " +
                        "after $OTHER []",
                    "no window: failed: $APP did not come to the front within 1000 ms; after null [NO_WINDOW]",
                ),
                ended,
            )
        }

    @Test
    fun aLaunchIsNotConfirmedByItsAppUnderAnAppWindowWhosePackageCannotBeRead() =
        runTest {
            // The window on top is an app's without a tree, over the launched app's;
            // it is there from the start (the wait for the app sees it), or only once the read after
            // the settle is made again.
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
            val readAgain = timings.launchWaitMs + timings.settleCapMs + POLL_MS
            val ended =
                listOf("from the start" to 0L, "once read again" to readAgain).map { (name, hidden) ->
                    val screen = port(SurfaceKind.AGENT, timings)
                    val over = window(null, id = 2, layer = 10, displayId = AGENT)
                    shadowOf(over).setFocused(true)
                    host.windows += AGENT to host.windows.getValue(AGENT) + over
                    emptyUntil[AGENT] = testScheduler.currentTime + hidden
                    val outcome = screen.launch(LaunchTarget.App(APP))
                    val status = outcome.status
                    val described = if (status is ActionOutcome.Status.Failed) "failed: ${status.reason}" else "$status"
                    "$name: $described; after ${outcome.after?.pkg} ${outcome.after?.flags}"
                }

            val unconfirmed =
                "failed: could not confirm $APP came to the front within 1000 ms: the app window on top cannot be read"
            assertEquals(
                listOf("from the start: $unconfirmed; after $APP []", "once read again: $unconfirmed; after $APP []"),
                ended,
            )
        }

    @Test
    fun aLaunchIsConfirmedOnlyByTheTopMostAppWindowOfTheReadAfter() =
        runTest {
            // The wait for the app sees it on top, then the read after finds an
            // app window without a tree over it or another app's window over it; or the
            // only app window on top has no tree from the start.
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
            val cells = listOf("covered by an unreadable window", "covered by another app", "only an unreadable window")
            val ended =
                cells.map { name ->
                    val screen = port(SurfaceKind.AGENT, timings)
                    val app = host.windows.getValue(AGENT).single()
                    val over =
                        if (name == "covered by another app") {
                            val root = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER)
                            window(root, id = 2, layer = 10, displayId = AGENT)
                        } else {
                            window(null, id = 2, layer = 10, displayId = AGENT).also { shadowOf(it).setFocused(true) }
                        }
                    if (name == "only an unreadable window") {
                        host.windows += AGENT to listOf(over)
                    } else {
                        // The read before the launch, the wait's first look, then the read after.
                        val third = (reads[AGENT]?.size ?: 0) + 3
                        onRead = { if (reads.getValue(AGENT).size >= third) host.windows += AGENT to listOf(app, over) }
                    }
                    val outcome = screen.launch(LaunchTarget.App(APP))
                    onRead = {}
                    val status = outcome.status
                    val described = if (status is ActionOutcome.Status.Failed) "failed: ${status.reason}" else "$status"
                    "$name: $described; after ${outcome.after?.pkg} ${outcome.after?.flags}"
                }

            val unconfirmed =
                "failed: could not confirm $APP came to the front within 1000 ms: the app window on top cannot be read"
            assertEquals(
                listOf(
                    "covered by an unreadable window: $unconfirmed; after $APP []",
                    "covered by another app: failed: $APP came to the front within 1000 ms " +
                        "but $OTHER is on top now; after $OTHER []",
                    "only an unreadable window: $unconfirmed; after null []",
                ),
                ended,
            )
        }

    @Test
    fun aLaunchedAppThatCameToTheFrontAndLeftNoWindowNamesNoAppOnTop() =
        runTest {
            // The wait sees the app on top, then the display shows no window from the read after
            // on; no app is on top to name.
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
            val screen = port(SurfaceKind.AGENT, timings)
            // The read before the launch, the wait's first look, then the read after.
            val third = (reads[AGENT]?.size ?: 0) + 3
            onRead = { if (reads.getValue(AGENT).size >= third) emptyUntil[AGENT] = Long.MAX_VALUE }

            val outcome = screen.launch(LaunchTarget.App(APP))

            val status = outcome.status
            val described = if (status is ActionOutcome.Status.Failed) "failed: ${status.reason}" else "$status"
            assertEquals(
                "failed: $APP came to the front within 1000 ms but is not on top any more; after null [NO_WINDOW]",
                "$described; after ${outcome.after?.pkg} ${outcome.after?.flags}",
            )
        }

    @Test
    fun aLinkOrASystemIntentIsWaitedForUntilAnotherAppIsKnownToBeOnTop() =
        runTest {
            // Once the link or the system intent is opened, the window on top is an app's without
            // a tree, over the app that was on top before; or another app is on top. The reads:
            // before the launch, the wait's first look, then the read after.
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
            val settled = timings.settleCapMs
            val ended =
                byAnotherApp.flatMap { (opened, target) ->
                    listOf("an unreadable window on top", "another app on top").map { name ->
                        val screen = port(SurfaceKind.AGENT, timings)
                        val app = host.windows.getValue(AGENT).single()
                        val over =
                            if (name == "another app on top") {
                                val root = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER)
                                window(root, id = 2, layer = 10, displayId = AGENT)
                            } else {
                                window(null, id = 2, layer = 10, displayId = AGENT)
                            }
                        val start = testScheduler.currentTime
                        val first = reads[AGENT]?.size ?: 0
                        onRead = {
                            if (reads.getValue(AGENT).size >= first + 2) host.windows += AGENT to listOf(app, over)
                        }
                        screen.launch(target)
                        onRead = {}
                        "$opened, $name: ${reads.getValue(AGENT).drop(first).map { it - start }}"
                    }
                }

            assertEquals(
                listOf(
                    "a link, an unreadable window on top: [0, 0, ${timings.launchWaitMs + settled}]",
                    "a link, another app on top: [0, 0, $settled]",
                    "a dial intent, an unreadable window on top: [0, 0, ${timings.launchWaitMs + settled}]",
                    "a dial intent, another app on top: [0, 0, $settled]",
                ),
                ended,
            )
        }

    @Test
    fun theWaitOfALinkOrASystemIntentStartsFromTheTopMostAppWindowNotFromAPackageUnderIt() =
        runTest {
            // Before the launch, an app window without a tree is on top of the app, whose package
            // the read before still has; the link or the system intent then opens a window of that
            // app on top. Another app is now known to be on top: the wait ends at once.
            val timings = TIMINGS.copy(launchWaitMs = 1_000, lateWindowMs = 1_000)
            val ended =
                byAnotherApp.map { (opened, target) ->
                    val screen = port(SurfaceKind.AGENT, timings)
                    val app = host.windows.getValue(AGENT).single()
                    val over = window(null, id = 2, layer = 10, displayId = AGENT)
                    shadowOf(over).setFocused(true)
                    host.windows += AGENT to listOf(app, over)
                    val page =
                        node("android.widget.FrameLayout", GEOMETRY.pixels, APP)
                            .with(button("Page", Rect(0, 0, 500, 100)))
                    val front = window(page, id = 3, layer = 20, displayId = AGENT)
                    val start = testScheduler.currentTime
                    val first = reads[AGENT]?.size ?: 0
                    // The read before the launch, then the wait's first look, which sees it opened.
                    onRead = {
                        if (reads.getValue(AGENT).size >= first + 2) host.windows += AGENT to listOf(app, over, front)
                    }
                    val outcome = screen.launch(target)
                    onRead = {}
                    val after = outcome.after?.elements?.map { it.name }
                    "$opened: $after ${reads.getValue(AGENT).drop(first).map { it - start }}"
                }

            assertEquals(
                listOf(
                    "a link: [Page, Inbox] [0, 0, ${timings.settleCapMs}]",
                    "a dial intent: [Page, Inbox] [0, 0, ${timings.settleCapMs}]",
                ),
                ended,
            )
        }

    @Test
    fun theWaitsAreCheckedWhenTheTimingsAreMade() {
        val made =
            listOf(
                "within the bound" to {
                    ScreenTimings(
                        noWindowWaitMs = MAX_NO_WINDOW_WAIT_MS,
                        noWindowPollMs = 1,
                        readDeadlineMs = MAX_NO_WINDOW_WAIT_MS + NO_WINDOW_READ_MARGIN_MS,
                    )
                },
                "longer than the bound" to { ScreenTimings(noWindowWaitMs = MAX_NO_WINDOW_WAIT_MS + 1) },
                "a poll as long as the wait" to { ScreenTimings(noWindowWaitMs = 100, noWindowPollMs = 100) },
                "no poll" to { ScreenTimings(noWindowPollMs = 0) },
                "no wait" to { ScreenTimings(noWindowWaitMs = 0) },
                // The default read deadline is the runtime's default re-check, 5 s.
                "leaving the margin of the read deadline" to { ScreenTimings(noWindowWaitMs = 3_500) },
                "into the margin of the read deadline" to { ScreenTimings(noWindowWaitMs = 3_501) },
                "a read deadline the default wait does not fit" to { ScreenTimings(readDeadlineMs = 3_000) },
                "no read deadline" to { ScreenTimings(readDeadlineMs = 0) },
            ).map { (name, make) -> "$name: ${runCatching(make).exceptionOrNull()?.message ?: "made"}" }

        assertEquals(
            listOf(
                "within the bound: made",
                "longer than the bound: noWindowWaitMs must be at most 5000, got 5001",
                "a poll as long as the wait: noWindowPollMs (100) must be shorter than noWindowWaitMs (100)",
                "no poll: ScreenTimings must be positive: {noWindowPollMs=0}",
                "no wait: ScreenTimings must be positive: {noWindowWaitMs=0}",
                "leaving the margin of the read deadline: made",
                "into the margin of the read deadline: noWindowWaitMs (3501) must leave 1500 ms of " +
                    "readDeadlineMs (5000) for the reads",
                "a read deadline the default wait does not fit: noWindowWaitMs (2000) must leave 1500 ms of " +
                    "readDeadlineMs (3000) for the reads",
                "no read deadline: ScreenTimings must be positive: {readDeadlineMs=0}",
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
        const val SYSTEM = AccessibilityWindowInfo.TYPE_SYSTEM

        /** Reads every 300 ms for 1 s: the last wait is cut to 100 ms. */
        val TIMINGS = ScreenTimings(noWindowWaitMs = WAIT_MS, noWindowPollMs = POLL_MS)
    }
}
