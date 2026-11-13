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
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TokenStatsKey
import dev.phoneagent.core.session.TokenTally
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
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
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * `tokenStats` over a log the loop wrote: when every cut request showed some text first, each
 * request it sent counts exactly once.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TokenStatsLoopTest {
    private val key = TokenStatsKey(RequestKind.MAIN, FakeChatModel.INFO.provider, FakeChatModel.INFO.model)

    /** The tally of the main conversation in [harness]'s log. */
    private suspend fun tally(harness: LoopHarness): TokenTally = tokenStats(harness.records()).getValue(key)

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
            val tally = tally(harness)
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

    @Test
    fun `a prefix cut by a stop is not the failed first attempt of the next turn after a resume`() =
        runTest {
            val model = FakeChatModel().hangs(delivered = "正在").fails(ModelError.Server(503, "busy"))
            val harness = LoopHarness(this, model)
            val loop = harness.start()
            loop.followup(text("打开设置"))
            model.awaitStarted(1)
            runCurrent()
            loop.stop(StopCause.USER)
            loop.awaitStopped()
            harness.resume().followup(text("继续"))
            advanceUntilIdle()
            model.assertConsumed()

            assertEquals(2, model.requests.size)
            assertEquals(TokenTally(interrupted = 1, failed = 1), tally(harness))
        }

    @Test
    fun `a prefix left by a turn an interceptor failure ended is not the failed first attempt of the next turn`() =
        runTest {
            var plans = 0
            val failsSecondPlan =
                Interceptor<RequestPlan, RequestPlan> { plan, chain ->
                    plans += 1
                    check(plans != 2) { "request interceptor bug" }
                    chain.proceed(plan)
                }
            val model = FakeChatModel().hangs(delivered = "正在").fails(ModelError.Server(503, "busy"))
            val interceptors = Interceptors(request = listOf(failsSecondPlan), requestError = emptyList())
            val harness = LoopHarness(this, model, interceptors = interceptors)
            val loop = harness.start()
            loop.followup(text("打开设置"))
            model.awaitStarted(1)
            runCurrent()
            loop.steer(text("换个说法"))
            advanceUntilIdle()
            loop.followup(text("再试一次"))
            advanceUntilIdle()
            model.assertConsumed()

            val events = harness.events()
            val first = events.only<TurnEnded>().first()
            assertEquals(TurnEndReason.FAILED, first.reason, "the interceptor failure ended turn 1")
            assertEquals(0, events.count { it is SessionResumed }, "one process: no resume")
            assertEquals(2, model.requests.size)
            assertEquals(TokenTally(interrupted = 1, failed = 1), tally(harness))
        }

    @Test
    fun `a prefix cut by a steer, then a stop before any text, is not the failed first attempt of the next turn`() =
        runTest {
            val model =
                FakeChatModel()
                    .hangs(delivered = "正在")
                    .hangs()
                    .fails(ModelError.Server(503, "busy"))
            val harness = LoopHarness(this, model)
            val loop = harness.start()
            loop.followup(text("打开设置"))
            model.awaitStarted(1)
            runCurrent()
            loop.steer(text("换个说法"))
            model.awaitStarted(2)
            runCurrent()
            loop.stop(StopCause.USER)
            loop.awaitStopped()
            harness.resume().followup(text("继续"))
            advanceUntilIdle()
            model.assertConsumed()

            // Three sent; the stopped second attempt showed nothing, so the log has no record of it.
            assertEquals(3, model.requests.size)
            assertEquals(TokenTally(interrupted = 1, failed = 1), tally(harness))
        }

    @Test
    fun `a prefix of a second attempt cut by a stop is not the failed second attempt of the next turn`() =
        runTest {
            // claude-c-r3 S-1 (wp04's L7): in each turn a steer before any text makes the next request attempt 2.
            val model =
                FakeChatModel()
                    .hangs()
                    .hangs(delivered = "正在")
                    .hangs()
                    .fails(ModelError.Server(503, "busy"))
            val harness = LoopHarness(this, model)
            val loop = harness.start()
            loop.followup(text("打开设置"))
            model.awaitStarted(1)
            runCurrent()
            loop.steer(text("换个说法"))
            model.awaitStarted(2)
            runCurrent()
            loop.stop(StopCause.USER)
            loop.awaitStopped()
            val resumed = harness.resume()
            resumed.followup(text("继续"))
            model.awaitStarted(3)
            runCurrent()
            resumed.steer(text("换个说法"))
            advanceUntilIdle()
            model.assertConsumed()

            val events = harness.events()
            val prefixes = events.filterIsInstance<AssistantMessage>().filter { it.interrupted }
            assertEquals(listOf(2), prefixes.map { it.attempt }, "the stopped request was attempt 2 of turn 1")
            assertEquals(
                listOf(2),
                events.filterIsInstance<AssistantAttempt>().map { it.attempt },
                "and so is the failure",
            )
            // Four sent; the two steered first attempts showed nothing, so the log has no record of them.
            assertEquals(4, model.requests.size)
            assertEquals(TokenTally(interrupted = 1, failed = 1), tally(harness))
        }
}
