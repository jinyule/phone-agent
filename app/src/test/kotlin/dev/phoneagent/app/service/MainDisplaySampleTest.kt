package dev.phoneagent.app.service

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.APP
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.GestureAnswer
import dev.phoneagent.app.adapters.screen.HelperInput
import dev.phoneagent.app.adapters.screen.ImeConnection
import dev.phoneagent.app.adapters.screen.InputInjector
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.screen.RefDiffAnalyzer
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.Screenshot
import dev.phoneagent.app.adapters.screen.Stroke
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.adapters.screen.UserTaps
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.testing.PortTexts.SAMPLED_SLOWER
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.lang.ref.WeakReference

/**
 * On the main display a swipe is an accessibility gesture, whose moves the system sends at the
 * display's refresh rate, with no lower bound: at 15 Hz every 66 ms. The port reads how often from
 * the service ([ServiceScreenHost]) and the snapshot says it, so the policy judges a swipe there a
 * sample earlier; a swipe planned when the display sampled faster is not made. The display here
 * is the service's own main display, its refresh rate set; its windows and gestures are a fake's.
 * A 1440 x 3200 display with 32 px of touch slop and a long-press time of 400 ms; an item that only
 * takes a long press and deletes, from 60 px to 1140 px across, and a swipe from it across the
 * display in 315 ms, which the system still moves on the item at 264 ms (1171 px) and holds until
 * 315 ms: a long press at 15 Hz.
 */
@RunWith(AndroidJUnit4::class)
class MainDisplaySampleTest {
    private val service = Robolectric.buildService(AgentAccessibilityService::class.java).create().get()
    private val fake = FakeHost(sizes = mapOf(MAIN_DISPLAY to SIZE, HELPER_DISPLAY to SIZE))
    private val real = ServiceScreenHost(service, viewTouch = { ViewTouch(32, 400) })
    private val policy = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))

    /**
     * The service's main display, held for the whole test: the display manager keeps a display
     * only weakly, and a refresh rate set here lives on this one display's shadow. Let go, a
     * collection between setting the rate and the port reading it would hand the port a new
     * display at Robolectric's default 60 Hz.
     */
    private val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    private val held = UiAction.Swipe(Target.Point(50, 425), Target.Point(960, 425), 315)

    /** Whether the service says how often its main display samples a gesture. */
    private var sampleKnown = true

    init {
        show(MAIN_DISPLAY)
        show(HELPER_DISPLAY)
    }

    @Test(timeout = 60_000)
    fun atFifteenHertzTheSwipeIsJudgedALongPressOnTheMainDisplay() =
        runTest {
            refreshRate(15f)

            val screen = port(SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN)).snapshot(SnapshotOptions())

            assertEquals(IntentKind.DELETE to ConfirmReason.DELETE, decide(screen))
        }

    @Test(timeout = 60_000)
    fun aSwipePlannedAtSixtyHertzIsNotMadeOnceTheDisplaySamplesAtFifteen() =
        runTest {
            refreshRate(60f)
            val port = port(SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN))
            val planned = port.snapshot(SnapshotOptions())
            refreshRate(15f)

            val outcome = port.act(held, planned.id, judged = null)

            assertEquals(IntentKind.NAVIGATE to null, decide(planned))
            assertEquals(ActionOutcome.Status.Failed(SAMPLED_SLOWER), outcome.status)
            assertEquals(emptyList<Pair<Int, List<Stroke>>>(), fake.gestures)
            assertEquals("the screen read after it", IntentKind.DELETE to ConfirmReason.DELETE, decide(outcome.after))
            assertEquals(
                "its diff, against the planned screen",
                planned.id to true,
                outcome.diff?.let {
                    it.base to
                        it.isEmpty
                },
            )
        }

    /**
     * The policy judged the swipe by a frame at 30 Hz at least, whatever the snapshot says
     * (`PressRules.frameOn`): a display that slows down within that still gets the swipe; one
     * that slows down beyond it does not, also when the snapshot said nothing of its sample.
     */
    @Test(timeout = 60_000)
    fun aSwipeIsMadeWhenTheDisplaySlowsDownWithinTheFrameThePolicyJudgedItBy() =
        runTest {
            val made = ActionOutcome.Status.Ok to 1

            assertEquals(
                listOf(made, made),
                listOf(madeAfter(120f, 8, now = 60f), madeAfter(60f, 16, now = 30f)),
            )
        }

    @Test(timeout = 60_000)
    fun aSwipePlannedOnASnapshotThatSaysNoSampleIsNotMadeOnceTheDisplaySamplesAtFifteen() =
        runTest {
            assertEquals(ActionOutcome.Status.Failed(SAMPLED_SLOWER) to 0, madeAfter(60f, null, now = 15f))
        }

    @Test(timeout = 60_000)
    fun aSwipeIsCheckedAgainstThePressRulesPassedToThePort() =
        runTest {
            refreshRate(60f)
            sampleKnown = false
            val port = port(SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), tuning = PolicyTuning(gestureFrameMs = 70))
            val snapshot = port.snapshot(SnapshotOptions())
            assertEquals(null, snapshot.touch?.gestureSampleMs)
            sampleKnown = true
            refreshRate(15f)

            val outcome = port.act(held, snapshot.id, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf(MAIN_DISPLAY), fake.gestures.map { it.first })
        }

    @Test(timeout = 60_000)
    fun theSlowestSampleSeenCountsAfterTheDisplaySamplesFasterAgainAndASwipePlannedThenIsMade() =
        runTest {
            val port = port(SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN))
            refreshRate(15f)
            port.snapshot(SnapshotOptions())
            refreshRate(60f)

            val planned = port.snapshot(SnapshotOptions())
            val outcome = port.act(held, planned.id, judged = null)

            assertEquals(IntentKind.DELETE to ConfirmReason.DELETE, decide(planned))
            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf(MAIN_DISPLAY), fake.gestures.map { it.first })
        }

    @Test(timeout = 60_000)
    fun onABackgroundDisplayTheHelpersMovesAreTheOnesSentAndTheSampleDoesNotCount() =
        runTest {
            refreshRate(60f)
            val helper = FakeHelperCore()
            val port = port(SurfaceRef(HELPER_DISPLAY, SurfaceKind.AGENT), HelperInput(helper))
            val planned = port.snapshot(SnapshotOptions())
            refreshRate(15f)

            val outcome = port.act(held, planned.id, judged = null)

            assertEquals(IntentKind.NAVIGATE to null, decide(planned))
            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(1, helper.strokes.size)
        }

    @Test(timeout = 60_000)
    fun theRefreshRateSetHoldsAcrossAGarbageCollection() {
        refreshRate(120f)

        collectGarbage()

        assertEquals(8, real.gestureSampleMs(MAIN_DISPLAY))
    }

    /**
     * What becomes of [held] planned on a fresh port's snapshot of the main display at [planned]
     * Hz, which says [plannedMs] (`null`: the service did not say), and made at [now] Hz: its
     * status and how many gestures were sent.
     */
    private suspend fun TestScope.madeAfter(
        planned: Float,
        plannedMs: Int?,
        now: Float,
    ): Pair<ActionOutcome.Status, Int> {
        refreshRate(planned)
        sampleKnown = plannedMs != null
        val port = port(SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN))
        val snapshot = port.snapshot(SnapshotOptions())
        assertEquals(plannedMs, snapshot.touch?.gestureSampleMs)
        assertEquals(IntentKind.NAVIGATE to null, decide(snapshot))
        sampleKnown = true
        refreshRate(now)
        val gestures = fake.gestures.size
        val outcome = port.act(held, snapshot.id, judged = null)
        return outcome.status to fake.gestures.size - gestures
    }

    private fun refreshRate(hz: Float) {
        shadowOf(display).setRefreshRate(hz)
    }

    /** Runs the collector until an object only weakly reachable is gone, as one may at any time. */
    @Suppress("ExplicitGarbageCollectionCall") // What is only weakly held must be gone for the test to mean anything.
    private fun collectGarbage() {
        val sentinel = WeakReference(Any())
        var tries = 0
        while (sentinel.get() != null && tries++ < GC_TRIES) System.gc()
        assertNull("no garbage collection happened", sentinel.get())
    }

    /** The item on [displayId] of [fake]. */
    private fun show(displayId: Int) {
        val item =
            node("android.view.View", Rect(60, 1300, 1140, 1408)) {
                text = "删除"
                isLongClickable = true
            }
        val pixels = Rect(0, 0, SIZE.width, SIZE.height)
        val root = node("android.widget.FrameLayout", pixels).with(item)
        val window = window(root, id = 1, layer = 1, displayId = displayId)
        shadowOf(window).setBoundsInScreen(pixels)
        fake.windows = fake.windows + (displayId to listOf(window))
    }

    private fun TestScope.port(
        surface: SurfaceRef,
        injector: InputInjector? = null,
        tuning: PolicyTuning = PolicyTuning(),
    ) = AndroidScreen(
        surface = surface,
        connection = { onDisplay(real) },
        system = TestSystem(),
        analyzer = RefDiffAnalyzer(),
        options =
            AndroidScreen.Options(
                injector = injector,
                io = StandardTestDispatcher(testScheduler),
                tuning = tuning,
            ),
    )

    /**
     * What [real], the service's host, says about how its main display takes touches, with
     * [fake]'s windows, events and gestures. The background display's touch is the main one's
     * too: the service has no such display here.
     */
    private fun onDisplay(real: ServiceScreenHost): ScreenHost =
        object : ScreenHost by real {
            override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> = fake.windowsOn(displayId)

            override fun displaySize(displayId: Int): Size? = fake.displaySize(displayId)

            override fun gestureSampleMs(displayId: Int): Int? =
                if (sampleKnown) real.gestureSampleMs(displayId) else null

            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface = real.touchOf(MAIN_DISPLAY, size)

            override val events: Flow<A11yEvent> get() = fake.events

            override fun recentWindowStates(displayId: Int): List<A11yEvent> = fake.recentWindowStates(displayId)

            override val userTaps: UserTaps get() = fake.userTaps

            override suspend fun dispatchStrokes(
                displayId: Int,
                strokes: List<Stroke>,
            ): GestureAnswer = fake.dispatchStrokes(displayId, strokes)

            override fun performGlobalAction(action: Int): Boolean = fake.performGlobalAction(action)

            override suspend fun screenshot(displayId: Int): Screenshot = fake.screenshot(displayId)

            override suspend fun windowScreenshot(windowId: Int): Screenshot? = fake.windowScreenshot(windowId)

            override fun imeConnection(): ImeConnection? = fake.imeConnection()

            override suspend fun showProbeWindow(displayId: Int): ProbeOverlay = fake.showProbeWindow(displayId)
        }

    /** The intent and, when it asks, the reason the policy gives [held] on [screen]. */
    private fun decide(screen: ScreenSnapshot?): Pair<IntentKind, ConfirmReason?> {
        val on = requireNotNull(screen) { "no screen" }
        val call =
            ToolCall(
                id = ToolCallId("c1"),
                taskId = TaskId("t1"),
                sessionId = SessionId("s1"),
                name = "phone_swipe",
                args =
                    JsonObject(
                        mapOf(
                            "x1" to JsonPrimitive(held.from.x),
                            "y1" to JsonPrimitive(held.from.y),
                            "x2" to JsonPrimitive(held.to.x),
                            "y2" to JsonPrimitive(held.to.y),
                            "durationMs" to JsonPrimitive(held.durationMs),
                        ),
                    ),
                reason = "a synthetic list",
            )
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, on)
        val context = PolicyContext(call.taskId, SecurityLevel.STANDARD, false, on, operatedPackages = setOf(APP))
        val verdict = policy.engine.evaluate(call, intent, context)
        return intent.kind to (verdict as? Verdict.Confirm)?.card?.reason
    }
}

private val SIZE = Size(1440, 3200)

private const val MAIN_DISPLAY = Display.DEFAULT_DISPLAY

/** A background display the helper injects into, which the service does not know. */
private const val HELPER_DISPLAY = 11

private const val GC_TRIES = 20
