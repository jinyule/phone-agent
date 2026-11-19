@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.graphics.Rect
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.RefDiffAnalyzer
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The runtime's look at the agent display after a take-back that succeeded, while the display
 * shows no window for a while (WP14 D PR1 r1 S2): its re-reads end within the runtime's re-check,
 * so the look is recorded, with the window when it came back in time and as a display with no
 * window when it did not.
 */
@RunWith(AndroidJUnit4::class)
class TakeBackNoWindowTest {
    private val task = TaskId("t1")

    /**
     * com.mail's task 77 handed over and answered; once the helper moves it back, the display shows
     * no window, until [backAfterMs] later. The screen the runtime recorded after the handoff ended.
     */
    private suspend fun TestScope.lookAfterTheTakeBack(backAfterMs: Long?): String {
        val source = FakeSource()
        val helper = FakeHelperCore(pid = 100)
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(helper)
        runCurrent()
        val display = surfaces.ready(task)
        surfaces.started(task, MAIL)
        helper.top[display.displayId] = 77
        val inbox =
            node("android.widget.FrameLayout", GEOMETRY.pixels, MAIL).with(button("Inbox", Rect(0, 0, 500, 100), MAIL))
        val shown = mapOf(display.displayId to listOf(window(inbox, id = 1, layer = 1, displayId = display.displayId)))
        val host = FakeHost(shown, sizes = mapOf(display.displayId to Size(GEOMETRY.width, GEOMETRY.height)))
        helper.onCall = { call ->
            if (call == "moveTask 77 ${display.displayId}") {
                host.windows = mapOf(display.displayId to emptyList())
                if (backAfterMs != null) {
                    backgroundScope.launch {
                        delay(backAfterMs)
                        host.windows = shown
                    }
                }
            }
        }
        val screen =
            AndroidScreen(
                surface = display,
                connection = { host },
                system = TestSystem(),
                analyzer = RefDiffAnalyzer(),
                options = AndroidScreen.Options(io = StandardTestDispatcher(testScheduler)),
            )
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("s1"))
        val loop =
            AgentLoop.start(
                setup(files, screen, surfaces),
                SessionId("s1"),
                TaskStarted(SecurityLevel.STANDARD, false),
                backgroundScope,
            )
        loop.followup(UserInput(listOf(Part.Text("log in to the mail"))))
        val waiting = loop.phase.first { it is Phase.Waiting } as Phase.Waiting
        loop.answer(waiting.promptId!!, UserReply.HandoffDone)
        loop.phase.first { it == Phase.Done || it is Phase.Stopped }
        loop.stop(StopCause.USER)
        val events = SessionStore.read(files).records.map { it.event }
        val after = events.drop(events.indexOfFirst { it is HandoffEnded })
        val look = after.filterIsInstance<ScreenObserved>().firstOrNull()?.snapshot
        return look?.let { "${it.elements.map { element -> element.name }} ${it.flags}" } ?: "none"
    }

    /** The runtime of one task whose tool hands its app to the user, over [screen] and [surfaces]. */
    private fun TestScope.setup(
        files: SessionFiles,
        screen: AndroidScreen,
        surfaces: HelperSurfaces,
    ): AgentSetup {
        val tool =
            FakeTool("hand", RiskClass.WRITE) { _, context ->
                context.interaction.handOff(HandoffKind.LOGIN, "log in")
                ToolResult.ok("done")
            }
        return AgentSetup(
            task,
            files,
            RequestPlan(
                FakeChatModel().calls(FakeChatModel.call("c1", "hand")).answers("done"),
                listOf(PromptBlock("identity", "test")),
                listOf(tool.def),
            ),
            ToolRegistry(listOf(tool), ToolGroup.entries),
            PolicyEngine { _, _, _ -> Verdict.Allow },
            IntentResolver { _, _, _ -> ActionIntent(IntentKind.INPUT) },
            screen = screen,
            surfaces = surfaces,
            clock = Clock { testScheduler.currentTime },
            timeSource = testScheduler.timeSource,
        )
    }

    @Test
    fun theLookAfterATakeBackWaitsOutAShortGapAndOtherwiseSaysTheDisplayHasNoWindow() =
        runTest {
            val got =
                listOf(
                    "back after 1 s: ${lookAfterTheTakeBack(backAfterMs = 1_000)}",
                    "not back: ${lookAfterTheTakeBack(backAfterMs = null)}",
                )

            assertEquals(listOf("back after 1 s: [Inbox] []", "not back: [] [NO_WINDOW]"), got)
        }

    private companion object {
        const val MAIL = "com.mail"
    }
}
