package dev.phoneagent.eval.harness

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import java.util.concurrent.atomic.AtomicInteger

/**
 * The model requests a batch may send, [limit] in all (`-Peval.maxRequests`, which has no
 * default). Mode A takes one before each request ([BudgetedModel]); mode B counts what the phone
 * reports it sent, after the fact ([spend]), and gives a task at most what is [left]. Then [spent] is
 * at least what was sent, unless the full log of a mode B task could not be read, so not all it
 * sent was counted ([uncounted]).
 */
internal class RequestBudget(
    val limit: Int,
) {
    init {
        require(limit > 0) { "a batch needs at least one request, got $limit" }
    }

    private val used = AtomicInteger()

    @Volatile
    private var lost = false

    /** Whether a mode B task may have sent more than [spent] counts of it: the phone was lost first. */
    val isUncounted: Boolean get() = lost

    /** The requests sent or spent so far; may pass [limit] by what mode B's last task overran. */
    val spent: Int get() = used.get()

    /** The requests left, never below 0. */
    val left: Int get() = (limit - used.get()).coerceAtLeast(0)

    /** Takes one request when one is left; `false` (and nothing taken) when none is. */
    fun take(): Boolean = used.getAndUpdate { if (it < limit) it + 1 else it } < limit

    /** Counts [requests] the phone sent. */
    fun spend(requests: Int) {
        require(requests >= 0) { "requests are not negative: $requests" }
        used.addAndGet(requests)
    }

    /** Counts the [requests] a task's reports said it sent before the phone was lost; it may have sent more. */
    fun uncounted(requests: Int) {
        spend(requests)
        lost = true
    }
}

/**
 * [model], sending only while [budget] has a request left. A request past it is not sent: it fails
 * as [ModelError.QuotaExceeded], which stops the batch like a spent quota of the gateway does.
 */
internal class BudgetedModel(
    private val model: ChatModel,
    private val budget: RequestBudget,
) : ChatModel by model {
    override suspend fun complete(
        request: ChatRequest,
        onDelta: (Delta) -> Unit,
    ): ChatResponse {
        if (!budget.take()) throw ModelError.QuotaExceeded("the batch's ${budget.limit} requests are spent")
        return model.complete(request, onDelta)
    }
}
