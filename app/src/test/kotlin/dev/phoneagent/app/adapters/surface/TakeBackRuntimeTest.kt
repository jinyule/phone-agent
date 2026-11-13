@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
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
import dev.phoneagent.core.session.HandoffMoved
import dev.phoneagent.core.session.HandoffPlace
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [HelperSurfaces]' take-back under core's real runtime (WP14 r2 B): where the session log's
 * handoff/moved records put the app when the helper changes during the take-back, on both of the
 * runtime's ways back (the user answers, or the tool cuts the handoff off).
 */
@RunWith(AndroidJUnit4::class)
class TakeBackRuntimeTest {
    private val task = TaskId("t1")

    /**
     * One handoff of com.mail's task 77 through a tool's `handOff`: answered by the user (the
     * runtime's handOver takes it back), or, with [cut], cut off by the tool after 1000 ms (its
     * giveBack takes it back). With [change], another helper connects at the old helper's re-mute
     * and the old one's display, and the app on it, are gone. The handoff/moved places logged.
     */
    private suspend fun TestScope.movesOf(
        cut: Boolean,
        change: Boolean,
    ): List<HandoffPlace> {
        val source = FakeSource()
        val old = FakeHelperCore(pid = 100)
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(old)
        runCurrent()
        val display = surfaces.ready(task)
        surfaces.started(task, "com.mail")
        old.top[display.displayId] = 77
        val tool =
            FakeTool("hand", RiskClass.WRITE) { _, context ->
                if (cut) {
                    withTimeoutOrNull(CUT_MS) { context.interaction.handOff(HandoffKind.LOGIN, "log in") }
                } else {
                    context.interaction.handOff(HandoffKind.LOGIN, "log in")
                }
                ToolResult.ok("done")
            }
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("s1"))
        val setup =
            AgentSetup(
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
                surfaces = surfaces,
                clock = Clock { testScheduler.currentTime },
                timeSource = testScheduler.timeSource,
            )
        val loop = AgentLoop.start(setup, SessionId("s1"), TaskStarted(SecurityLevel.STANDARD, false), backgroundScope)
        if (change) {
            old.onCall = { call ->
                if (call == "setAudioMuted com.mail true") {
                    source.connect(FakeHelperCore(pid = 101))
                    old.displays.clear()
                    old.top.remove(display.displayId)
                }
            }
        }
        loop.followup(UserInput(listOf(Part.Text("log in to the mail"))))
        val waiting = loop.phase.first { it is Phase.Waiting } as Phase.Waiting
        if (!cut) loop.answer(waiting.promptId!!, UserReply.HandoffDone)
        loop.phase.first { it == Phase.Done || it is Phase.Stopped }
        loop.stop(StopCause.USER)
        return SessionStore
            .read(files)
            .records
            .map { it.event }
            .filterIsInstance<HandoffMoved>()
            .map { it.to }
    }

    @Test
    fun aHelperChangeDuringEitherTakeBackOfTheRuntimeLeavesWhereTheAppIsUnknown() =
        runTest {
            val got =
                listOf(
                    "answered, the helper changes: ${movesOf(cut = false, change = true)}",
                    "cut off, the helper changes: ${movesOf(cut = true, change = true)}",
                    "answered, the same helper: ${movesOf(cut = false, change = false)}",
                    "cut off, the same helper: ${movesOf(cut = true, change = false)}",
                )

            assertEquals(
                listOf(
                    "answered, the helper changes: [USER, UNKNOWN]",
                    "cut off, the helper changes: [USER, UNKNOWN]",
                    "answered, the same helper: [USER, UNKNOWN, AGENT]",
                    "cut off, the same helper: [USER, UNKNOWN, AGENT]",
                ),
                got,
            )
        }

    private companion object {
        const val CUT_MS = 1_000L
    }
}
