package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelError
import kotlinx.coroutines.withTimeoutOrNull

/**
 * This model's reply to [request] ([ChatModel.complete]), or a [ModelError.Network] when the call
 * has not returned [deadlineMs] after it started (no deadline when it is `null`): the adapters'
 * read timeout only bounds the silence between two bytes, so a server that keeps sending keep-alive
 * bytes could hold one request open for ever. The call is cancelled at the deadline (the adapters
 * then cancel the HTTP call and close its connection) and its own timeout never leaves this
 * function as a cancellation. A cancellation of the caller before the deadline (a stop, a steer)
 * propagates as it is. The deadline's error needs the model to end with the cancellation once
 * cancelled, as both adapters do; a model that fails otherwise once cancelled keeps its own error,
 * which then goes to `requestError` as it is.
 */
internal suspend fun ChatModel.completeWithin(
    deadlineMs: Long?,
    request: ChatRequest,
    onDelta: (Delta) -> Unit,
): ChatResponse =
    if (deadlineMs == null) {
        complete(request, onDelta)
    } else {
        withTimeoutOrNull(deadlineMs) { complete(request, onDelta) }
            ?: throw ModelError.Network("model request passed its $deadlineMs ms deadline")
    }
