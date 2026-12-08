package dev.phoneagent.core.agent

import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.testing.FakeChatModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Settings validated where they are loaded, and small loop values. */
class LoopConfigTest {
    @Test
    fun `bad limits fail on construction`() {
        val bad =
            listOf(
                { LoopConfig(maxStepsPerTurn = 0) } to "maxStepsPerTurn must be >= 1, got 0",
                { LoopConfig(maxContinuationsPerTurn = -1) } to "maxContinuationsPerTurn must be >= 0, got -1",
                { LoopConfig(maxReconfirmations = -1) } to "maxReconfirmations must be >= 0, got -1",
                { LoopConfig(confirmTimeoutMs = 0) } to "confirmTimeoutMs must be > 0, got 0",
                { LoopConfig(questionTimeoutMs = 0) } to "questionTimeoutMs must be > 0, got 0",
                { LoopConfig(handoffTimeoutMs = 0) } to "handoffTimeoutMs must be > 0, got 0",
                { LoopConfig(recheckScreenTimeoutMs = 0) } to "recheckScreenTimeoutMs must be > 0, got 0",
                { LoopConfig(takeBackTimeoutMs = 0) } to "takeBackTimeoutMs must be > 0, got 0",
            )
        for ((build, message) in bad) {
            assertEquals(message, assertThrows<IllegalArgumentException> { build() }.message)
        }
        val edge = LoopConfig(maxStepsPerTurn = 1, maxContinuationsPerTurn = 0, maxReconfirmations = 0)
        assertEquals(1, edge.maxStepsPerTurn)
        assertEquals(LoopConfig.DEFAULT_MAX_RECONFIRMATIONS, LoopConfig().maxReconfirmations)
        assertEquals(1, LoopConfig.DEFAULT_MAX_RECONFIRMATIONS)
    }

    @Test
    fun `a stop is given 15 seconds unless configured, between 1 ms and 5 minutes`() {
        assertEquals(15_000L, LoopConfig().stopDeadlineMs)
        assertEquals(1L, LoopConfig(stopDeadlineMs = 1).stopDeadlineMs)
        assertEquals(300_000L, LoopConfig(stopDeadlineMs = 300_000).stopDeadlineMs)
        assertThrows<IllegalArgumentException> { LoopConfig(stopDeadlineMs = 300_001) }
        assertThrows<IllegalArgumentException> { LoopConfig(stopDeadlineMs = 0) }
        assertThrows<IllegalArgumentException> { LoopConfig(stopDeadlineMs = -1) }
    }

    @Test
    fun `a stop deadline out of range is refused naming its bounds`() {
        for (bad in listOf(0L, -1L, 300_001L)) {
            assertEquals(
                "stopDeadlineMs must be > 0 and <= 300000, got $bad",
                assertThrows<IllegalArgumentException> { LoopConfig(stopDeadlineMs = bad) }.message,
            )
        }
    }

    @Test
    fun `a model request is given 10 minutes unless configured, between 1 ms and 30 minutes`() {
        assertEquals(600_000L, LoopConfig().modelRequestDeadlineMs)
        assertEquals(1L, LoopConfig(modelRequestDeadlineMs = 1).modelRequestDeadlineMs)
        assertEquals(1_800_000L, LoopConfig(modelRequestDeadlineMs = 1_800_000).modelRequestDeadlineMs)
        val above = assertThrows<IllegalArgumentException> { LoopConfig(modelRequestDeadlineMs = 1_800_001) }
        assertEquals("modelRequestDeadlineMs must be > 0 and <= 1800000, got 1800001", above.message)
        val zero = assertThrows<IllegalArgumentException> { LoopConfig(modelRequestDeadlineMs = 0) }
        assertEquals("modelRequestDeadlineMs must be > 0 and <= 1800000, got 0", zero.message)
        assertThrows<IllegalArgumentException> { LoopConfig(modelRequestDeadlineMs = -1) }
        assertNull(
            LoopConfig(modelRequestDeadlineMs = null).modelRequestDeadlineMs,
            "none, for a model bounding its own wait",
        )
    }

    @Test
    fun `a retry never waits a negative time`() {
        assertThrows<IllegalArgumentException> { Recovery.Retry(-1) }
        assertEquals(0, Recovery.Retry(0).delayMs)
    }

    @Test
    fun `an interrupted prefix keeps only the delivered text`() {
        val streaming = Streaming(attempt = 2, info = FakeChatModel.INFO)
        assertNull(streaming.interrupted(), "nothing delivered")
        streaming.add(Delta.Text("Hel"))
        streaming.add(Delta.Reasoning("thinking"))
        streaming.add(Delta.Text("lo"))
        val prefix = streaming.interrupted()!!
        assertEquals("Hello", streaming.delivered)
        assertEquals(
            listOf(
                dev.phoneagent.core.model.Part
                    .Text("Hello"),
            ),
            prefix.parts,
        )
        assertEquals(2, prefix.attempt)
        assertEquals(true, prefix.interrupted)
        assertNull(prefix.stopReason)
    }
}
