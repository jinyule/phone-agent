@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.adapters.surface.helperSurfaces
import dev.phoneagent.app.adapters.surface.ready
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RequestPlan
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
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
import dev.phoneagent.core.session.HandoffMoved
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolRegistry
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A task of the controller on an agent display, under core's real runtime, whose helper is
 * replaced around a handoff: the run stops with an error and the user is told, whether the helper
 * went while the app was taken back or after.
 */
@RunWith(AndroidJUnit4::class)
class DisplayLostRuntimeTest {
    private val task = TaskId("t1")

    /**
     * One handoff of com.mail's task 77, answered by the user. Another helper connects at the old
     * helper's re-mute of com.mail ([duringTakeBack]), or once the take-back has returned, while
     * the tool still runs. How the run stopped, the problem shown, and the handoff/moved places.
     */
    private suspend fun TestScope.helperReplaced(duringTakeBack: Boolean): String {
        val source = FakeSource()
        val old = FakeHelperCore(pid = 100)
        val io = StandardTestDispatcher(testScheduler)
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
        source.connect(old)
        runCurrent()
        val display = surfaces.ready(task)
        surfaces.started(task, "com.mail")
        old.top[display.displayId] = 77
        val replace = {
            source.connect(FakeHelperCore(pid = 101))
            old.displays.clear()
            old.top.remove(display.displayId)
        }
        if (duringTakeBack) old.onCall = { call -> if (call == "setAudioMuted com.mail true") replace() }
        val tool =
            FakeTool("hand", RiskClass.WRITE) { _, context ->
                context.interaction.handOff(HandoffKind.LOGIN, "log in")
                if (!duringTakeBack) {
                    replace()
                    awaitCancellation()
                }
                ToolResult.ok("done")
            }
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("s1"))
        val setup = setupOf(files, tool, surfaces)
        val plan = SurfacePlan.Agent(task, surfaces, checkNotNull(surfaces.displayOf(task)), io)
        val session = AppTaskSession(setup, StandardTestDispatcher(testScheduler), plan)
        val tasks =
            TaskController(backgroundScope) { scope, _ ->
                StartedTask(session, session.start(SessionId("s1"), TaskStarted(SecurityLevel.STANDARD, false), scope))
            }

        tasks.send("log in to the mail")
        val stopped =
            withTimeout(WAIT_MS) {
                val waiting =
                    tasks.view
                        .first { it.chat?.phase is Phase.Waiting }
                        .chat
                        ?.phase as Phase.Waiting
                tasks.answer(checkNotNull(waiting.promptId), UserReply.HandoffDone)
                tasks.view.first { it.chat?.phase is Phase.Stopped }
            }
        val places =
            SessionStore
                .read(files)
                .records
                .map { it.event }
                .filterIsInstance<HandoffMoved>()
                .map { it.to }
        return "${stopped.chat?.phase}, ${stopped.problem}, $places"
    }

    /** A task whose model calls [tool] once and is then done, on the agent displays of [surfaces]. */
    private fun TestScope.setupOf(
        files: SessionFiles,
        tool: FakeTool,
        surfaces: HelperSurfaces,
    ): AgentSetup =
        AgentSetup(
            task,
            files,
            RequestPlan(
                FakeChatModel().calls(FakeChatModel.call("c1", tool.def.name)).answers("done"),
                listOf(PromptBlock("identity", "test")),
                listOf(tool.def),
            ),
            ToolRegistry(listOf(tool), ToolGroup.entries),
            PolicyEngine { _, _, _ -> Verdict.Allow },
            IntentResolver { _, _, _ -> ActionIntent(IntentKind.INPUT) },
            surfaces = surfaces,
            clock = Clock { testScheduler.currentTime },
            timeSource = testScheduler.timeSource,
        )

    @Test
    fun aHelperReplacedDuringOrAfterTheTakeBackStopsTheRunWithAnErrorTheUserIsToldOf() =
        runTest {
            val got =
                listOf(
                    "during the take-back: ${helperReplaced(duringTakeBack = true)}",
                    "after it returned: ${helperReplaced(duringTakeBack = false)}",
                )

            assertEquals(
                listOf(
                    "during the take-back: Stopped(cause=ERROR), DISPLAY_LOST, [USER, UNKNOWN]",
                    "after it returned: Stopped(cause=ERROR), DISPLAY_LOST, [USER, UNKNOWN, AGENT]",
                ),
                got,
            )
        }

    private companion object {
        const val WAIT_MS = 60_000L
    }
}
