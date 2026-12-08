package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.LoopConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ClientConfigTest {
    @Test
    fun `every bound is accepted, one past it is refused at construction`() {
        val minute = 60_000L
        val accepted =
            listOf(
                ClientConfig(idleMs = minute),
                ClientConfig(idleMs = 60 * minute),
                ClientConfig(queueLimit = 1),
                ClientConfig(queueLimit = 16),
                ClientConfig(maxSteps = 1),
                ClientConfig(maxSteps = 1000),
                ClientConfig(waitForUserMs = 10_000),
                ClientConfig(waitForUserMs = 15 * minute),
            )
        assertEquals(8, accepted.size)
        val refused =
            listOf(
                { ClientConfig(idleMs = minute - 1) } to "idleMs",
                { ClientConfig(idleMs = 60 * minute + 1) } to "idleMs",
                { ClientConfig(queueLimit = 0) } to "queueLimit",
                { ClientConfig(queueLimit = 17) } to "queueLimit",
                { ClientConfig(maxSteps = 0) } to "maxSteps",
                { ClientConfig(maxSteps = 1001) } to "maxSteps",
                { ClientConfig(waitForUserMs = 9_999) } to "waitForUserMs",
                { ClientConfig(waitForUserMs = 15 * minute + 1) } to "waitForUserMs",
            )
        for ((build, field) in refused) {
            val failure = assertThrows<IllegalArgumentException> { build() }
            assertEquals(field, failure.message?.substringBefore(' '), failure.message)
        }
    }

    @Test
    fun `the loop gets the step limit and the waits for the user, and no request deadline`() {
        val base =
            LoopConfig(maxStepsPerTurn = 7, confirmTimeoutMs = 1, handoffTimeoutMs = 2, modelRequestDeadlineMs = 3)
        val config = ClientConfig(maxSteps = 30, waitForUserMs = 20_000)
        assertEquals(
            base.copy(
                maxStepsPerTurn = 30,
                confirmTimeoutMs = 20_000,
                handoffTimeoutMs = 20_000,
                modelRequestDeadlineMs = null,
            ),
            config.loopConfig(base),
        )
        assertEquals(
            LoopConfig(
                maxStepsPerTurn = 400,
                confirmTimeoutMs = 300_000,
                handoffTimeoutMs = 300_000,
                modelRequestDeadlineMs = null,
            ),
            ClientConfig().loopConfig(),
        )
    }

    @Test
    fun `a client name that is empty counts as none`() {
        val texts = ClientTexts()
        assertEquals(texts.openedFor(null), texts.openedFor(""))
        assertEquals("电脑通过 MCP 直接调用手机工具（客户端自称：未说明）。", texts.openedFor(""))
        assertEquals("电脑通过 MCP 直接调用手机工具（客户端自称：x）。", texts.openedFor("x"))
    }
}
