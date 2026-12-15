package dev.phoneagent.app.service

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Size
import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.RefDiffAnalyzer
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.Stroke
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.show
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.lang.ref.WeakReference

/**
 * How often the system sends a move of an accessibility gesture, as `AccessibilityService`
 * works it out ([gestureSampleMsOf]), and what the port makes of it on the main display: each
 * snapshot says the slowest sample seen since the port was made; a background display's says none.
 */
@RunWith(AndroidJUnit4::class)
class GestureSampleTest {
    private val service = Robolectric.buildService(AgentAccessibilityService::class.java).create().get()
    private val host = ServiceScreenHost(service)

    /**
     * The service's main display, held for the whole test: the display manager keeps a display
     * only weakly, and a refresh rate set here lives on this one display's shadow. Let go, a
     * collection before the host reads it would give the host a new display at Robolectric's
     * default 60 Hz.
     */
    private val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    @Test
    fun theSampleIsWorkedOutAsAndroidDoes() {
        val r = Build.VERSION_CODES.R
        val s = Build.VERSION_CODES.S
        val q = Build.VERSION_CODES.Q
        val cases =
            listOf(
                Triple(r, 36, 15f) to 16,
                Triple(s, q, 15f) to 100,
                Triple(s, r, 15f) to 66,
                Triple(36, 36, null) to 100,
                Triple(36, 36, 15f) to 66,
                Triple(36, 36, 60f) to 16,
                Triple(36, 36, 90f) to 11,
                Triple(36, 36, 120f) to 8,
                Triple(36, 36, 0.5f) to 2000,
                Triple(36, 36, 0f) to Int.MAX_VALUE,
                Triple(36, 36, 1001f) to 100,
                Triple(36, 36, -60f) to 100,
                Triple(36, 36, Float.NaN) to 100,
            )
        assertEquals(
            cases.map { it.second },
            cases.map { (args, _) -> gestureSampleMsOf(args.first, args.second, args.third) },
        )
    }

    @Test(timeout = 60_000)
    fun theServiceSaysTheSampleAtItsDisplaysRefreshRateAndAHundredWithoutTheDisplay() {
        val read =
            listOf(15f, 60f, 120f).map {
                shadowOf(display).setRefreshRate(it)
                host.gestureSampleMs(Display.DEFAULT_DISPLAY)
            }

        assertEquals(listOf(66, 16, 8), read)
        assertEquals(100, host.gestureSampleMs(MISSING))
    }

    @Test(timeout = 60_000)
    fun theRefreshRateSetHoldsAcrossAGarbageCollection() {
        shadowOf(display).setRefreshRate(120f)

        collectGarbage()

        assertEquals(8, host.gestureSampleMs(Display.DEFAULT_DISPLAY))
    }

    /** Runs the collector until an object only weakly reachable is gone, as one may at any time. */
    @Suppress("ExplicitGarbageCollectionCall") // What is only weakly held must be gone for the test to mean anything.
    private fun collectGarbage() {
        val sentinel = WeakReference(Any())
        var tries = 0
        while (sentinel.get() != null && tries++ < GC_TRIES) System.gc()
        assertNull("no garbage collection happened", sentinel.get())
    }

    @Test
    fun aMainDisplaysSnapshotSaysTheSlowestSampleSeenAndTheScreenReadAfterAnActionToo() =
        runTest {
            val samples = ArrayDeque(listOf(16, 66, 16, 33))
            val port = port(sampling { samples.removeFirst() }, SurfaceRef(0, SurfaceKind.MAIN))

            val first = port.snapshot(SnapshotOptions()).touch
            val slow = port.snapshot(SnapshotOptions()).touch
            val faster = port.snapshot(SnapshotOptions()).touch
            val after = port.act(UiAction.Key(SystemKey.BACK), on = null, judged = null).after?.touch

            assertEquals(listOf(16, 66, 66, 66), listOf(first, slow, faster, after).map { it?.gestureSampleMs })
            assertEquals(TOUCH, first?.copy(gestureSampleMs = null))
        }

    @Test
    fun aSampleSlowerAtTheCheckBeforeASwipeThanWhenTheActionStartedIsSaidByTheScreenReadAfterIt() =
        runTest {
            // Read for the snapshot, when the action starts, and just before the swipe is sent.
            val samples = ArrayDeque(listOf(16, 16, 66))
            val fake = FakeHost().apply { show(button("OK", Rect(0, 1000, 500, 1100))) }
            val port = port(sampling(fake) { samples.removeFirst() }, SurfaceRef(0, SurfaceKind.MAIN))
            val planned = port.snapshot(SnapshotOptions())

            val outcome =
                port.act(
                    UiAction.Swipe(Target.Point(500, 800), Target.Point(500, 200), 300),
                    planned.id,
                    judged = null,
                )

            assertTrue("${outcome.status}", outcome.status is ActionOutcome.Status.Failed)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), fake.gestures)
            assertEquals(listOf(16, 66), listOf(planned, outcome.after).map { it?.touch?.gestureSampleMs })
        }

    @Test
    fun aBackgroundDisplaysSnapshotAndOneWhoseHostDoesNotSaySayNoSample() =
        runTest {
            val background = port(sampling { 66 }, SurfaceRef(0, SurfaceKind.AGENT)).snapshot(SnapshotOptions())
            val unsaid = port(sampling { null }, SurfaceRef(0, SurfaceKind.MAIN)).snapshot(SnapshotOptions())

            assertEquals(TOUCH, background.touch)
            assertNull(unsaid.touch?.gestureSampleMs)
            assertEquals(TOUCH, unsaid.touch)
        }

    /** [fake], one 1000 x 2000 display with a button, taking touches as [TOUCH], sampling as [next] says each time. */
    private fun sampling(
        fake: FakeHost = FakeHost().apply { show(button("OK", Rect(0, 1000, 500, 1100))) },
        next: () -> Int?,
    ): ScreenHost =
        object : ScreenHost by fake {
            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface = TOUCH

            override fun gestureSampleMs(displayId: Int): Int? = next()
        }

    private fun TestScope.port(
        host: ScreenHost,
        surface: SurfaceRef,
    ) = AndroidScreen(
        surface = surface,
        connection = { host },
        system = TestSystem(),
        analyzer = RefDiffAnalyzer(),
        options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
    )
}

private val TOUCH = TouchSurface(1000, 2000, 24, 400)

private const val MISSING = 42

private const val GC_TRIES = 20
