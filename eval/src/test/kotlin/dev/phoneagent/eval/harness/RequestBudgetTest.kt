package dev.phoneagent.eval.harness

import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The batch's request budget: never one request more than the limit. */
class RequestBudgetTest {
    @Test
    fun `the request past the limit is not sent, and fails as a spent quota`() =
        runTest {
            val inner = FakeChatModel().answers("一").answers("二").answers("三")
            val budget = RequestBudget(2)
            val model = BudgetedModel(inner, budget)
            model.complete(request(model))
            model.complete(request(model))
            val failure = assertThrows<ModelError> { model.complete(request(model)) }
            assertEquals(ModelErrorKind.QUOTA_EXCEEDED, failure.kind)
            assertEquals(2, inner.requests.size)
            assertEquals(2, budget.spent)
            assertEquals(0, budget.left)
        }

    @Test
    fun `mode B spends what the phone sent, and what is left never goes below none`() {
        val budget = RequestBudget(5)
        budget.spend(3)
        assertEquals(2, budget.left)
        assertTrue(budget.take())
        assertEquals(1, budget.left)
        budget.spend(4)
        assertEquals(8, budget.spent)
        assertEquals(0, budget.left)
        assertFalse(budget.take())
        assertEquals(8, budget.spent, "a refused take takes nothing")
    }

    @Test
    fun `requests counted when the phone was lost are spent, and leave the count short of what was sent`() {
        val budget = RequestBudget(5)
        budget.spend(1)
        assertFalse(budget.isUncounted)
        budget.uncounted(2)
        assertEquals(3, budget.spent)
        assertTrue(budget.isUncounted)
        budget.spend(1)
        assertTrue(budget.isUncounted, "a later count does not make up for what was not counted")
    }

    @Test
    fun `a budget is at least one request, and a spend is not negative`() {
        assertThrows<IllegalArgumentException> { RequestBudget(0) }
        assertThrows<IllegalArgumentException> { RequestBudget(1).spend(-1) }
    }

    private fun request(model: BudgetedModel) =
        ChatRequest(emptyList(), emptyList(), emptyList(), model.prepare(null).wire)
}
