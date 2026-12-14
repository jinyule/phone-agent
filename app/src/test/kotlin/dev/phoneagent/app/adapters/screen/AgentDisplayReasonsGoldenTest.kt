package dev.phoneagent.app.adapters.screen

import android.content.Intent
import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.HeldDisplay
import dev.phoneagent.app.adapters.surface.SpillWatch
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.app.task.CapabilitiesOnly
import dev.phoneagent.app.testing.AppGolden
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import dev.phoneagent.privileged.StartResult as HelperStart

/**
 * The model-visible reasons the agent display gives (`AGENTS.md` §5), in one golden file: a launch
 * for each answer of the helper, one covered by another app after it came and one under an app
 * window that cannot be read, links, HOME, touches without the helper or refused by it, a refused
 * click, typing no level could do; the effects of an app coming up on the main display; the page of
 * a display that shows no window. Produced by the real port, in its [SpillWatch], over a fake
 * helper; core's goldens pin how a tool result frames a reason and an effect.
 */
@RunWith(AndroidJUnit4::class)
class AgentDisplayReasonsGoldenTest {
    private val host = FakeHost(sizes = mapOf(AGENT to Size(GEOMETRY.width, GEOMETRY.height)))
    private val helper = FakeHelperCore()

    /** What a link without a package resolves to; "android" is the chooser, `null` nothing. */
    private var resolves: String? = "com.browser"

    /** The uptime clock. */
    private val clock = TestSystem()

    private val base =
        object : ScreenSystem by clock {
            override fun resolvedPackage(intent: Intent): String? = intent.`package` ?: resolves
        }

    private fun TestScope.port(
        injector: InputInjector? = HelperInput(helper),
        analyzer: SnapshotAnalyzer = RefDiffAnalyzer(),
    ) = AndroidScreen(
        surface = SurfaceRef(AGENT, SurfaceKind.AGENT),
        connection = { host },
        system = HelperScreenSystem(base, helper) {},
        analyzer = analyzer,
        options = AndroidScreen.Options(injector = injector, io = StandardTestDispatcher(testScheduler)),
    )

    private fun show(
        pkg: String,
        vararg nodes: AccessibilityNodeInfo,
    ) {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, pkg).with(*nodes)
        host.windows = mapOf(AGENT to listOf(window(root, id = 1, layer = 1, displayId = AGENT)))
    }

    private fun launcher() = show(LAUNCHER, button("Home", Rect(0, 0, 500, 100), LAUNCHER))

    private fun inbox() = show(MAIL, button("Inbox", Rect(0, 0, 500, 100), MAIL))

    private fun ScreenSnapshot.ref(name: String): Target.Ref = Target.Ref(elements.single { it.name == name }.ref)

    private fun describe(status: ActionOutcome.Status): String =
        when (status) {
            ActionOutcome.Status.Ok -> "ok"
            is ActionOutcome.Status.Failed -> "failed: ${status.reason}"
            is ActionOutcome.Status.Refused -> "refused: ${status.reason}"
            ActionOutcome.Status.OwnApp -> "own app"
            is ActionOutcome.Status.StaleRef -> "stale: ${status.reason.hint}"
            is ActionOutcome.Status.LaunchRefused -> "launch refused: ${status.reason}"
        }

    /** [outcome]'s status, then its notes when it has any. */
    private fun describe(outcome: ActionOutcome): String =
        describe(outcome.status) + if (outcome.notes.isEmpty()) "" else "; notes ${outcome.notes}"

    private suspend fun TestScope.launches(): List<String> {
        val lines = ArrayList<String>()
        val answers =
            listOf(
                "OK" to HelperStart.OK,
                "COLD_IGNORED" to HelperStart.COLD_IGNORED,
                "IN_USE_ON_MAIN" to HelperStart.IN_USE_ON_MAIN,
                "NOT_FOUND" to HelperStart.NOT_FOUND,
                "ERROR" to HelperStart.ERROR,
                "IN_USE_BY_AGENT" to HelperStart.IN_USE_BY_AGENT,
                "REFUSED" to HelperStart.REFUSED,
                "NOT_EXPORTED" to HelperStart.NOT_EXPORTED,
                "PERMISSION_NOT_HELD" to HelperStart.PERMISSION_NOT_HELD,
                "APP_OP_DENIED" to HelperStart.APP_OP_DENIED,
                "ACTION_PERMISSION_NOT_HELD" to HelperStart.ACTION_PERMISSION_NOT_HELD,
                "LOCKED" to HelperStart.LOCKED,
                "TASK_ELSEWHERE" to HelperStart.TASK_ELSEWHERE,
                "an unknown code (99)" to UNKNOWN_CODE,
            )
        for ((name, code) in answers) {
            // Only a start may be followed by the app coming to the front or not.
            val started = code == HelperStart.OK || code == HelperStart.COLD_IGNORED
            for (arrives in if (started) listOf(false, true) else listOf(false)) {
                launcher()
                helper.startAnswer = code
                helper.onCall = { call -> if (arrives && call.startsWith("startActivity")) inbox() }
                val outcome = port().launch(LaunchTarget.App(MAIL, cold = true))
                val shown =
                    when {
                        !started -> ""
                        arrives -> "; the app comes to the front"
                        else -> "; the app does not come to the front"
                    }
                lines += "launch $MAIL cold; the helper answers $name$shown: ${describe(outcome)}"
            }
        }
        lines += "launch $MAIL cold; the helper answers OK; the app comes to the front only once the display is " +
            "read again: ${describe(launchShownOnTheReadAgain())}"
        lines += "launch $MAIL cold; the helper answers OK; the app comes to the front, then another app's window " +
            "covers it: ${describe(launchCovered())}"
        lines += "launch $MAIL cold; the helper answers OK; the app window on top cannot be read: " +
            describe(launchUnderAnUnreadableWindow())
        helper.onCall = {}
        helper.startAnswer = HelperStart.OK
        lines += "launch $MAIL cold; the helper is gone: ${launchWithTheHelperGone()}"
        for ((name, resolved) in listOf("several apps and no default" to "android", "no app" to null)) {
            launcher()
            resolves = resolved
            val outcome = port().launch(LaunchTarget.Link("https://example.com/a"))
            lines += "open a link that $name can open: ${describe(outcome.status)}"
        }
        return lines
    }

    /**
     * A launch whose app shows no window, and no event, until the read after the wait for it and
     * the settle has been made again once.
     */
    private suspend fun TestScope.launchShownOnTheReadAgain(): ActionOutcome {
        val timings = ScreenTimings()
        launcher()
        helper.startAnswer = HelperStart.OK
        helper.onCall = { call ->
            if (call.startsWith("startActivity")) {
                host.windows = mapOf(AGENT to emptyList())
                backgroundScope.launch {
                    delay(timings.launchWaitMs + timings.settleCapMs + timings.noWindowPollMs)
                    inbox()
                }
            }
        }
        return port().launch(LaunchTarget.App(MAIL, cold = true))
    }

    /**
     * A launch whose app comes to the front, then another app's window covers it before the read
     * after the settle: the read after decides, and names the app on top.
     */
    private suspend fun TestScope.launchCovered(): ActionOutcome {
        val timings = ScreenTimings()
        launcher()
        helper.startAnswer = HelperStart.OK
        helper.onCall = { call ->
            if (call.startsWith("startActivity")) {
                inbox()
                backgroundScope.launch {
                    delay(timings.settleCapMs / 2)
                    val mail = host.windows.getValue(AGENT).single()
                    val other = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER)
                    host.windows = mapOf(AGENT to listOf(mail, window(other, id = 2, layer = 10, displayId = AGENT)))
                }
            }
        }
        return port().launch(LaunchTarget.App(MAIL, cold = true))
    }

    /** A launch whose app comes up under an app window whose package cannot be read: not confirmed. */
    private suspend fun TestScope.launchUnderAnUnreadableWindow(): ActionOutcome {
        launcher()
        helper.startAnswer = HelperStart.OK
        helper.onCall = { call ->
            if (call.startsWith("startActivity")) {
                inbox()
                val over = window(null, id = 2, layer = 10, displayId = AGENT).also { shadowOf(it).setFocused(true) }
                host.windows = mapOf(AGENT to host.windows.getValue(AGENT) + over)
            }
        }
        return port().launch(LaunchTarget.App(MAIL, cold = true))
    }

    /** The model-facing launch failure reason omits the unavailable helper's raw error text. */
    private suspend fun TestScope.launchWithTheHelperGone(): String {
        launcher()
        helper.fail = "SecurityException: $HELPER_TEXT"
        val ended =
            try {
                "returned ${describe(port().launch(LaunchTarget.App(MAIL, cold = true)).status)}"
            } catch (unavailable: ScreenUnavailableException) {
                "unavailable: ${unavailable.message}"
            }
        helper.fail = null
        check(HELPER_TEXT !in ended) { "the helper's own text reached the reason: $ended" }
        return ended
    }

    private suspend fun TestScope.touches(): List<String> {
        val lines = ArrayList<String>()
        launcher()
        lines += "HOME: ${describe(port().act(UiAction.Key(SystemKey.HOME), null, judged = null).status)}"
        val point = UiAction.Tap(Target.Point(500, 500))
        val swipe = UiAction.Swipe(Target.Point(500, 800), Target.Point(500, 200), durationMs = 300)
        lines +=
            "tap a point without the helper: ${describe(port(injector = null).act(point, null, judged = null).status)}"
        lines += "swipe without the helper: ${describe(port(injector = null).act(swipe, null, judged = null).status)}"
        helper.strokeAnswer = false
        lines += "tap a point, the helper does not inject: ${describe(port().act(point, null, judged = null).status)}"
        lines += "swipe, the helper does not inject: ${describe(port().act(swipe, null, judged = null).status)}"
        helper.strokeAnswer = true

        val refusing = button("Pay", Rect(0, 200, 500, 300))
        refusing.log.answer = { _, _ -> false }
        show(APP, refusing)
        val screen = port()
        val planned = screen.snapshot()
        lines += "tap by ref, the app answers the click false: " +
            describe(screen.act(UiAction.Tap(planned.ref("Pay")), planned.id, judged = null).status)
        return lines
    }

    private suspend fun TestScope.typing(): String {
        val field =
            node("android.widget.EditText", Rect(0, 400, 1000, 500)) {
                isEditable = true
                isFocused = true
                text = ""
                contentDescription = "Amount"
            }
        field.log.answer = { id, _ -> id != AccessibilityNodeInfo.ACTION_SET_TEXT }
        show(APP, field)
        val screen = port()
        val planned = screen.snapshot()
        val outcome = screen.act(UiAction.Type(planned.ref("Amount"), "42"), planned.id, judged = null)
        return "type into a field that refuses SET_TEXT: ${describe(outcome.status)}"
    }

    /** The agent display's port in its [SpillWatch], on a display of its own. */
    private fun TestScope.watched(): ScreenPort {
        val held = HeldDisplay(helper, AGENT, FrameSource(FakeFrameQueue()))
        return SpillWatch(port(), held, { host }, base, SpillWatch.Options(io = StandardTestDispatcher(testScheduler)))
    }

    /** [SPILL] comes up on the main display at [at]; with [tapped], the user taps it right after. */
    private fun spillAt(
        at: Long,
        tapped: Boolean = false,
    ) {
        helper.arrivals += SPILL.copy(at = at)
        helper.top[SpillJudge.MAIN] = SPILL.taskId
        if (tapped) host.userTaps.offer(A11yEvent(SpillJudge.MAIN, CLICKED, SPILL.packageName, null, at = at + 100))
    }

    /** Nothing on the main display, no task moved, the launcher on the agent display, the clock at 0. */
    private fun calm() {
        launcher()
        helper.arrivals.clear()
        helper.top.remove(SpillJudge.MAIN)
        helper.on.clear()
        helper.onCall = {}
        clock.now = 0
    }

    /** Runs [then] when the helper injects a tap. */
    private fun whenTapped(then: () -> Unit) {
        helper.onCall = { call -> if (call.startsWith("injectStroke")) then() }
    }

    /** Taps of a point while, or after, an app comes up on the main display, as [SpillWatch] tells them (D6, D7). */
    private suspend fun TestScope.spills(): List<String> {
        val lines = ArrayList<String>()
        val point = UiAction.Tap(Target.Point(500, 500))

        fun line(
            what: String,
            outcome: ActionOutcome,
        ) = "tap a point$what: ${describe(outcome.status)}; effect ${outcome.effect}"

        calm()
        whenTapped { spillAt(300) }
        lines += line("; an app comes up on the main display", watched().act(point, null, judged = null))

        calm()
        val screen = watched()
        screen.act(point, null, judged = null)
        spillAt(2_000)
        clock.now = 3_000
        lines +=
            line(" after an app came up on the main display after the last tap", screen.act(point, null, judged = null))

        // Last: the user's tap stays recorded.
        calm()
        whenTapped { spillAt(300, tapped = true) }
        lines +=
            line(
                "; an app comes up on the main display and the user taps it",
                watched().act(point, null, judged = null),
            )
        helper.onCall = {}
        return lines
    }

    /** A snapshot of the display while it shows no window, read again to the end, as the model reads it. */
    private suspend fun TestScope.noWindow(): String {
        val assembly = assemble(CapabilitiesOnly, ProductConfig(setOf(OWN), setOf("PhoneAgent")))
        host.windows = mapOf(AGENT to emptyList())
        val page = assembly.presenter.page(port(analyzer = assembly.analyzer).snapshot(), SnapshotDetail.BRIEF)
        return "snapshot with no window after noWindowWaitMs:\n" + page.prependIndent("  ")
    }

    @Test
    fun theReasonsTheAgentDisplayGivesTheModel() =
        runTest {
            val lines = launches() + touches() + typing() + spills() + noWindow()

            AppGolden.assertMatches("agent-display/reasons.expected.txt", lines.joinToString("\n"))
        }

    private companion object {
        const val AGENT = 11
        const val LAUNCHER = "com.launcher"
        const val MAIL = "com.mail"
        const val OTHER = "com.other"
        const val UNKNOWN_CODE = 99
        const val HELPER_TEXT = "Permission Denial: raw text of the helper's system"
        const val CLICKED = AccessibilityEvent.TYPE_VIEW_CLICKED

        /** A new task on top of the main display; its time is the test's. */
        val SPILL =
            MainArrival(
                7,
                "com.chat",
                0,
                at = 0,
                from = SpillJudge.NEW,
                sameTask = false,
                standard = true,
                now = 0,
                seq = 0,
            )
    }
}
