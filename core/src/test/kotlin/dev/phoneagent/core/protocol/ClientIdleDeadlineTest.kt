@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A computer's task has no total deadline of a model request (`ClientConfig.loopConfig`): its
 * model waits for the computer's next call, and only the idle wait ends that, however short the
 * product's deadline is.
 */
class ClientIdleDeadlineTest {
    private val tool =
        FakeTool("phone_tap", risk = RiskClass.WRITE, properties = mapOf("n" to FakeTool.INTEGER)) { _, _ ->
            ToolResult.ok("点了")
        }

    @Test
    fun `the wait for the computer's next call outlasts the product's request deadline and ends idle`() =
        runTest {
            val rig = ClientRig(this, listOf(tool), loopBase = LoopConfig(modelRequestDeadlineMs = DEADLINE_MS))
            val answer =
                async {
                    rig.tasks
                        .submit(
                            call(
                                "phone_tap",
                                1,
                                buildJsonObject {
                                    put("n", 1)
                                    put("reason", "点第 1 个")
                                },
                            ),
                        ).answer()
                }
            runCurrent()
            answer.await()
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()

            val events = rig.events(1)
            assertEquals(
                emptyList<AssistantAttempt>(),
                events.filterIsInstance<AssistantAttempt>(),
                "no failed request",
            )
            assertEquals(TurnEndReason.COMPLETED, events.filterIsInstance<TurnEnded>().single().reason)
            assertEquals(
                listOf(Part.Text(ClientTexts().idleEnd)),
                events.filterIsInstance<AssistantMessage>().last().parts,
            )
        }

    private companion object {
        /** Far below the idle wait. */
        const val DEADLINE_MS = 1_000L
    }
}
