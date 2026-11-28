package dev.phoneagent.app.service

import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.APP
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.RefDiffAnalyzer
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowDisplayManager

/**
 * What a snapshot of a background display says about touches when the service cannot read them
 * as views do: on a display 320 dp wide (1080 x 2399 px at 540 dpi), Android's 8 dp are 27 px,
 * 28 cells across, wider than the least slop of 24. A swipe from a send button at the left edge
 * to 132 across ends its last move at 127.4, within them.
 */
@RunWith(AndroidJUnit4::class)
class TouchFallbackTest {
    private val service = Robolectric.buildService(AgentAccessibilityService::class.java).create().get()
    private val narrow = ShadowDisplayManager.addDisplay("w320dp-h711dp-540dpi")

    /** A send button at the left edge of [narrow]. */
    private val fake =
        FakeHost().apply {
            val root =
                node(
                    "android.widget.FrameLayout",
                    Rect(0, 0, 1080, 2400),
                    APP,
                ).with(button("发送", Rect(0, 960, 109, 1080)))
            windows = mapOf(narrow to listOf(window(root, id = 1, layer = 1, displayId = narrow)))
        }

    /** [fake]'s windows on [real]'s display. */
    private fun on(real: ServiceScreenHost): ScreenHost =
        object : ScreenHost by fake {
            override fun displaySize(displayId: Int): Size? = real.displaySize(displayId)

            override fun touchOf(
                displayId: Int,
                size: Size,
            ): TouchSurface = real.touchOf(displayId, size)
        }

    private fun TestScope.port(host: ScreenHost) =
        AndroidScreen(
            surface = SurfaceRef(narrow, SurfaceKind.AGENT),
            connection = { host },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
        )

    @Test(timeout = 60_000)
    fun aDisplayGoneBetweenReadingItsSizeAndItsTouchMakesTheScreenUnavailable() =
        runTest {
            val real = ServiceScreenHost(service)
            val host =
                object : ScreenHost by fake {
                    override fun displaySize(displayId: Int): Size? =
                        real.displaySize(displayId).also { ShadowDisplayManager.removeDisplay(displayId) }

                    override fun touchOf(
                        displayId: Int,
                        size: Size,
                    ): TouchSurface? = real.touchOf(displayId, size)
                }

            val error = runCatchingUnavailable { port(host).snapshot(SnapshotOptions()) }

            assertEquals("display $narrow does not exist", error)
        }

    @Test(timeout = 60_000)
    fun whenTheSlopCannotBeReadTheSnapshotSays8DpAtTheDisplaysDensity() =
        runTest {
            val unread = ServiceScreenHost(service, viewTouch = { ViewTouch(-1, 500) })

            val snapshot = port(on(unread)).snapshot(SnapshotOptions())

            assertEquals(TouchSurface(1080, 2399, 27, 500), snapshot.touch)
            assertEquals(IntentKind.OUTWARD to ConfirmReason.OUTWARD, decide(snapshot))
            assertEquals(IntentKind.NAVIGATE to null, decide(snapshot.copy(touch = null)))
        }

    @Test(timeout = 60_000)
    fun whenTheLongPressTimeCannotBeReadAnyHeldSwipeMayBeALongPress() =
        runTest {
            val unread = ServiceScreenHost(service, viewTouch = { ViewTouch(54, 0) })

            val snapshot = port(on(unread)).snapshot(SnapshotOptions())

            assertEquals(TouchSurface(1080, 2399, 54, 1), snapshot.touch)
        }

    /** What the policy makes of a swipe from the send button to 132 across on [screen], and the reason it asks. */
    private fun decide(screen: ScreenSnapshot): Pair<IntentKind, ConfirmReason?> {
        val policy = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
        val call =
            ToolCall(
                id = ToolCallId("c1"),
                taskId = TaskId("t1"),
                sessionId = SessionId("s1"),
                name = "phone_swipe",
                args =
                    JsonObject(
                        mapOf(
                            "x1" to JsonPrimitive(50),
                            "y1" to JsonPrimitive(425),
                            "x2" to JsonPrimitive(132),
                            "y2" to JsonPrimitive(425),
                            "durationMs" to JsonPrimitive(300),
                        ),
                    ),
                reason = "a synthetic chat",
            )
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, screen)
        val context = PolicyContext(call.taskId, SecurityLevel.STANDARD, false, screen, operatedPackages = setOf(APP))
        val verdict = policy.engine.evaluate(call, intent, context)
        return intent.kind to (verdict as? Verdict.Confirm)?.card?.reason
    }
}

/** The message of the [ScreenUnavailableException] [block] fails with; what it returned otherwise. */
private suspend fun runCatchingUnavailable(block: suspend () -> Any?): String? =
    try {
        "returned ${block()}"
    } catch (unavailable: ScreenUnavailableException) {
        // The failure under test: the port says the display is not there.
        unavailable.message
    }
