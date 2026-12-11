@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * A run makes one screen-port call at a time (`ScreenPort`), also when a reply asks for two tools
 * that are both `concurrencySafe`: the reply's first call runs, the second is skipped and never
 * reaches the port.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScreenCallsOneAtATimeTest {
    @Test
    fun `two concurrency-safe screen reads in one reply reach the port one at a time`() =
        runTest(timeout = 10.seconds) {
            var entered = 0
            var active = 0
            var highest = 0
            val screen =
                object : ScreenPort by ScriptedScreen() {
                    override suspend fun awaitChange(timeoutMs: Long): Boolean {
                        entered++
                        active++
                        highest = maxOf(highest, active)
                        try {
                            delay(timeoutMs)
                            return true
                        } finally {
                            active--
                        }
                    }
                }
            val look =
                FakeTool("look") { _, ctx ->
                    checkNotNull(ctx.screen).awaitChange(WAIT_MS)
                    ToolResult.ok("looked")
                }
            assertTrue(look.concurrencySafe)
            val model = FakeChatModel().calls(call("c1", "look"), call("c2", "look")).answers("好了")
            val harness = LoopHarness(this, model, tools = listOf(look), screen = screen)
            val loop = harness.start()

            loop.followup(text("看两遍"))
            advanceUntilIdle()
            assertEquals(Phase.Done, loop.phase.value)
            assertEquals(1, entered, "the second call never reached the port")
            assertEquals(1, highest, "one call in the port at a time")
            assertEquals(listOf("c1"), look.calls.map { it.id.value })
            loop.stop(StopCause.USER)
            advanceUntilIdle()
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    private companion object {
        const val WAIT_MS = 100L
    }
}
