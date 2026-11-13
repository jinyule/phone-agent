@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.core.session.TokenStatsKey
import dev.phoneagent.core.session.TokenTally
import dev.phoneagent.core.session.tokenStats
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * `tokenStats` over a log the loop wrote: when every cut request showed some text first, each
 * request it sent counts exactly once.
 */
class TokenStatsLoopTest {
    @Test
    fun `a steered, two failed and three answered requests, as the loop records them`() =
        runTest {
            val usage = Usage(1000, 40, cacheReadTokens = 600)
            val model =
                FakeChatModel()
                    .replies(ChatResponse(listOf(Part.Text("看一下"), call("c1", "look")), StopReason.TOOL_USE, usage))
                    .hangs(delivered = "正在")
                    .replies(ChatResponse(listOf(Part.Text("好的")), StopReason.END_TURN, usage))
                    .fails(ModelError.Server(503, "busy"), delivered = "我先")
                    .fails(ModelError.Server(503, "busy"))
                    .answers("好了")
            val retrying = Interceptors(requestError = listOf(RetryInterceptor(random = Random(0))))
            val harness = LoopHarness(this, model, tools = listOf(FakeTool("look")), interceptors = retrying)
            val loop = harness.start()
            loop.followup(text("打开设置"))
            model.awaitStarted(2)
            runCurrent()
            loop.steer(text("换个说法"))
            advanceUntilIdle()
            loop.followup(text("再看看"))
            advanceUntilIdle()
            model.assertConsumed()

            val events = harness.records().map { it.event }
            val prefixes = events.filterIsInstance<AssistantMessage>().filter { it.interrupted }
            assertEquals(listOf("正在", "我先"), prefixes.map { (it.parts.single() as Part.Text).text })
            assertEquals(2, events.count { it is AssistantAttempt }, "one failure showed a prefix, one did not")
            val info = FakeChatModel.INFO
            val key = TokenStatsKey(RequestKind.MAIN, info.provider, info.model)
            val tally = tokenStats(harness.records()).getValue(key)
            assertEquals(model.requests.size, tally.requests)
            assertEquals(
                TokenTally(
                    reported = 2,
                    unreported = 1,
                    interrupted = 1,
                    failed = 2,
                    inputTokens = 2000,
                    outputTokens = 80,
                    cacheReadTokens = 1200,
                ),
                tally,
            )
        }
}
