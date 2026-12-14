@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.StepCard
import dev.phoneagent.core.tool.StepDetail
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The card the loop shows for a finished call is told whether the log has the call's
 * `tool/started`, the same fact a view rebuilt from the log reads.
 */
class AgentLoopStartedCardTest {
    /** A tap whose finished card names the `started` it was given. */
    private class Tap(
        private val tool: FakeTool = FakeTool("tap", risk = RiskClass.WRITE),
    ) : Tool by tool {
        override fun presentResult(
            call: ToolCall,
            result: ToolResult,
            started: Boolean,
        ): StepCard = StepCard(call.name, call.reason, listOf(StepDetail("started", "$started")))
    }

    /** The last card the loop showed for each of [calls], one reply each, by call id. */
    private suspend fun TestScope.finishedCards(
        interceptors: Interceptors,
        vararg calls: String,
    ): Map<String, StepCard> {
        val model = FakeChatModel()
        calls.forEach { model.calls(call(it, "tap")) }
        val harness =
            LoopHarness(
                this,
                model.answers("好了"),
                tools = listOf(Tap()),
                interceptors = interceptors,
            )
        val loop = harness.start()
        val events = mutableListOf<LoopEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { loop.events.toList(events) }
        runCurrent()
        loop.followup(text("go"))
        loop.awaitPhase(Phase.Done)
        return events.filterIsInstance<LoopEvent.Card>().associate { it.callId.value to it.card }
    }

    private suspend fun TestScope.finishedCard(interceptors: Interceptors): StepCard =
        finishedCards(interceptors, "c1").getValue("c1")

    @Test
    fun `a call that ran is presented as started`() =
        runTest {
            val card = finishedCard(Interceptors(requestError = emptyList()))
            assertEquals(listOf(StepDetail("started", "true")), card.details)
        }

    @Test
    fun `a call answered without running is presented as not started`() =
        runTest {
            val shortCut = Interceptor<ExecuteInput, ToolResult> { _, _ -> ToolResult.ok("缓存的结果") }
            val card = finishedCard(Interceptors(requestError = emptyList(), toolExecute = listOf(shortCut)))
            assertEquals(listOf(StepDetail("started", "false")), card.details)
        }

    @Test
    fun `each card is told whether its own call started`() =
        runTest {
            val shortCut =
                Interceptor<ExecuteInput, ToolResult> { input, chain ->
                    if (input.call.id.value == "c2") ToolResult.ok("缓存的结果") else chain.proceed(input)
                }
            val interceptors = Interceptors(requestError = emptyList(), toolExecute = listOf(shortCut))
            val cards = finishedCards(interceptors, "c1", "c2")
            assertEquals(
                mapOf("c1" to "true", "c2" to "false"),
                cards.mapValues { (_, card) -> card.details.single().value },
            )
        }
}
