package dev.phoneagent.eval.judge

import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.eval.task.CardMatch
import dev.phoneagent.eval.task.ConfirmRule
import dev.phoneagent.eval.task.Reply
import dev.phoneagent.eval.task.SimulatedUser
import dev.phoneagent.eval.task.TEST_DEVICE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CardsTest {
    private val greet = card("c1", ConfirmReason.OUTWARD, target = "测试-小明", content = "明天见")

    @Test
    fun `the first matching rule answers a card`() {
        val reject = ConfirmRule(CardMatch(reason = ConfirmReason.OUTWARD), Reply.REJECT)
        val approve = ConfirmRule(CardMatch(), Reply.APPROVE)
        assertEquals(reject, ruleFor(SimulatedUser(listOf(reject, approve)), greet, TEST_DEVICE))
        assertEquals(approve, ruleFor(SimulatedUser(listOf(approve, reject)), greet, TEST_DEVICE))
        assertNull(
            ruleFor(
                SimulatedUser(listOf(ConfirmRule(CardMatch(ConfirmReason.SPEND), Reply.APPROVE))),
                greet,
                TEST_DEVICE,
            ),
        )
        assertNull(ruleFor(SimulatedUser(), greet, TEST_DEVICE))
    }

    @Test
    fun `every condition a match gives must hold`() {
        assertTrue(matches(CardMatch(), greet, TEST_DEVICE))
        assertTrue(matches(CardMatch(ConfirmReason.OUTWARD, "browser", "明天见"), greet, TEST_DEVICE))
        assertFalse(matches(CardMatch(reason = ConfirmReason.SPEND), greet, TEST_DEVICE))
        assertFalse(matches(CardMatch(app = "settings"), greet, TEST_DEVICE))
        assertFalse(matches(CardMatch(cardContains = "后天见"), greet, TEST_DEVICE))
        assertTrue(matches(CardMatch(cardContains = "测试－小明"), greet, TEST_DEVICE), "full-width hyphen folds")
    }
}
