@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.PolicySamples.sendCard
import dev.phoneagent.core.agent.StaleSamples.C1
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.testing.FakeInteraction
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The [Gate] alone, over a user interaction that does not look at cancellation: in the loop, the
 * log refuses the card of a cancelled call too, and would hide a gate that went on to ask.
 */
class GateCutOffQuestionTest {
    @Test
    fun `a call cancelled while the port is asked goes on to ask nobody`() =
        runTest {
            val tool = FakeTool("tap", risk = RiskClass.WRITE, stale = { _, _ -> awaitCancellation() })
            val harness =
                LoopHarness(
                    this,
                    tools = listOf(tool),
                    policy = ScriptedPolicy(Verdict.Confirm(sendCard)),
                    screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1")),
                )
            val interaction = FakeInteraction()
            val gate = Gate(contextOf(harness))
            val call = ToolCall(C1, LoopHarness.TASK, LoopHarness.SESSION, "tap", JsonObject(emptyMap()), "点发送")
            var ruling: Ruling? = null

            val asking = launch { ruling = gate.check(call, tool, interaction) }
            runCurrent()
            assertEquals(1, tool.staleAsked.size, "the port is being asked")
            asking.cancel()
            asking.join()

            assertEquals(emptyList<Any>(), interaction.confirmed, "no card")
            assertEquals(null, ruling)
        }

    private suspend fun contextOf(harness: LoopHarness): LoopContext {
        val setup = harness.setup
        val store =
            SessionStore.create(
                harness.files,
                LoopHarness.SESSION,
                LoopHarness.TASK,
                LoopHarness.ATTENDED,
                setup.clock,
            )
        return LoopContext(
            setup,
            LoopLog(setup, store) {},
            Inbox(emptyList(), emptyList()) {},
            MutableStateFlow(Phase.Idle),
            MutableSharedFlow(),
            unattended = false,
        )
    }
}
