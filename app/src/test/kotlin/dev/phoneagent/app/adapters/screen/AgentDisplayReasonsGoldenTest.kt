package dev.phoneagent.app.adapters.screen

import android.content.Intent
import android.graphics.Rect
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.testing.AppGolden
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import dev.phoneagent.privileged.StartResult as HelperStart

/**
 * The model-visible reasons the agent display gives (WP14 B, AGENTS §5), in one golden file: a
 * launch for each answer of the helper, links, HOME, touches without the helper or refused by it, a
 * refused click, typing no level could do. Produced by the real port over a fake helper; core's
 * goldens pin how a tool result frames a reason.
 */
@RunWith(AndroidJUnit4::class)
class AgentDisplayReasonsGoldenTest {
    private val host = FakeHost(sizes = mapOf(AGENT to Size(GEOMETRY.width, GEOMETRY.height)))
    private val helper = FakeHelperCore()

    /** What a link without a package resolves to; "android" is the chooser, `null` nothing. */
    private var resolves: String? = "com.browser"

    private val base =
        object : ScreenSystem by TestSystem() {
            override fun resolvedPackage(intent: Intent): String? = intent.`package` ?: resolves
        }

    private fun TestScope.port(injector: InputInjector? = HelperInput(helper)) =
        AndroidScreen(
            surface = SurfaceRef(AGENT, SurfaceKind.AGENT),
            connection = { host },
            system = HelperScreenSystem(base, helper) {},
            analyzer = RefDiffAnalyzer(),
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
            is ActionOutcome.Status.StaleRef -> "stale: ${status.reason.hint}"
        }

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
                "LOCKED" to HelperStart.LOCKED,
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
                lines += "launch $MAIL cold; the helper answers $name$shown: ${describe(outcome.status)}"
            }
        }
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

    /** A launch while the helper does not answer, its own text in the failure (WP14 r1 B-S4). */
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
        lines += "HOME: ${describe(port().act(UiAction.Key(SystemKey.HOME), null).status)}"
        val point = UiAction.Tap(Target.Point(500, 500))
        val swipe = UiAction.Swipe(Target.Point(500, 800), Target.Point(500, 200), durationMs = 300)
        lines += "tap a point without the helper: ${describe(port(injector = null).act(point, null).status)}"
        lines += "swipe without the helper: ${describe(port(injector = null).act(swipe, null).status)}"
        helper.strokeAnswer = false
        lines += "tap a point, the helper does not inject: ${describe(port().act(point, null).status)}"
        lines += "swipe, the helper does not inject: ${describe(port().act(swipe, null).status)}"
        helper.strokeAnswer = true

        val refusing = button("Pay", Rect(0, 200, 500, 300))
        refusing.log.answer = { _, _ -> false }
        show(APP, refusing)
        val screen = port()
        val planned = screen.snapshot()
        lines += "tap by ref, the app answers the click false: " +
            describe(screen.act(UiAction.Tap(planned.ref("Pay")), planned.id).status)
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
        val outcome = screen.act(UiAction.Type(planned.ref("Amount"), "42"), planned.id)
        return "type into a field that refuses SET_TEXT: ${describe(outcome.status)}"
    }

    @Test
    fun theReasonsTheAgentDisplayGivesTheModel() =
        runTest {
            val lines = launches() + touches() + typing()

            AppGolden.assertMatches("agent-display/reasons.expected.txt", lines.joinToString("\n"))
        }

    private companion object {
        const val AGENT = 11
        const val LAUNCHER = "com.launcher"
        const val MAIL = "com.mail"
        const val UNKNOWN_CODE = 99
        const val HELPER_TEXT = "Permission Denial: raw text of the helper's system"
    }
}
