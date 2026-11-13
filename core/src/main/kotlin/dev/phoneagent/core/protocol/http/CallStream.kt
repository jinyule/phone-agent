package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.protocol.ClientAnswer
import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.protocol.JsonRpc
import dev.phoneagent.core.protocol.JsonRpcError
import dev.phoneagent.core.protocol.McpOutcome
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.time.Duration

/** The writing side of a [Connection]: each write within [deadline], or the connection counts as failed. */
internal class Outbound(
    private val connection: Connection,
    private val deadline: Duration,
) {
    /** Writes [bytes]: `false` when the connection failed, or the write stuck past the deadline. */
    suspend fun send(bytes: ByteArray): Boolean = withTimeoutOrNull(deadline) { connection.write(bytes) } == true
}

/**
 * A `tools/call` answered as an event stream (D9; Streamable HTTP §Sending Messages): queued, then
 * every [ToolServerConfig.streamInterval] a keep-alive comment, or, while the call waits on the
 * phone and the request has a progress token, a `notifications/progress` with a fixed message
 * ([ClientTexts.waiting], nothing the phone shows); then the answer. Anything the client sends
 * meanwhile, its leaving, or a write that fails or sticks gives the call up ([ClientCall.cancel],
 * D3): in every revision, closing the stream cancels.
 */
internal class CallStream(
    private val inbound: Inbound,
    private val outbound: Outbound,
    private val serving: Serving,
) {
    /** Answers [call] as an event stream once it ran; a call that cannot be queued gets an error. */
    suspend fun stream(call: McpOutcome.Call) {
        val handle = submitted(call)
        if (handle == null) {
            outbound.send(Responses.json(OK, serving.dispatcher.callError(call, INTERNAL), close = true))
            return
        }
        serving.streams(call.id, handle)
        try {
            if (!(outbound.send(Responses.STREAM) && relay(call, handle))) handle.cancel()
        } finally {
            serving.streamed(call.id, handle)
        }
    }

    private suspend fun submitted(call: McpOutcome.Call): ClientCall? =
        try {
            serving.submit(call)
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // The task's session could not be created or reopened: the client learns only that.
            null
        }

    /** Streams until [handle] is answered (`true`) or the client is gone (`false`). */
    private suspend fun relay(
        call: McpOutcome.Call,
        handle: ClientCall,
    ): Boolean =
        coroutineScope {
            val answer = async { handle.answer() }
            val left = launch { inbound.awaitAny() }
            pump(call, handle, answer, left).also {
                left.cancel()
                answer.cancel()
            }
        }

    private suspend fun pump(
        call: McpOutcome.Call,
        handle: ClientCall,
        answer: Deferred<ClientAnswer>,
        left: Job,
    ): Boolean {
        var ticks = 0
        var answered: Boolean? = null
        while (answered == null) {
            val step =
                withTimeoutOrNull(serving.config.streamInterval) {
                    select<Step> {
                        answer.onAwait { Step.Answered(it) }
                        left.onJoin { Step.Left }
                    }
                } ?: Step.Tick
            answered =
                when (step) {
                    Step.Tick -> {
                        ticks += 1
                        if (outbound.send(tick(call, handle.waitingFor, ticks))) null else false
                    }

                    Step.Left -> {
                        false
                    }

                    is Step.Answered -> {
                        outbound.send(Responses.event(final(call, step.answer)))
                        true
                    }
                }
        }
        return answered
    }

    /** A keep-alive, or progress [n] when [call] has a token and waits for [waiting]. */
    private fun tick(
        call: McpOutcome.Call,
        waiting: WaitReason?,
        n: Int,
    ): ByteArray {
        val token = call.progressToken
        return if (token == null || waiting == null) {
            Responses.KEEP_ALIVE
        } else {
            val params =
                buildJsonObject {
                    put("progressToken", token.toJson())
                    put("progress", n)
                    put("message", serving.texts.waiting(waiting))
                }
            Responses.event(JsonRpc.notification(PROGRESS, params))
        }
    }

    private fun final(
        call: McpOutcome.Call,
        answer: ClientAnswer,
    ): String =
        when (answer) {
            is ClientAnswer.Result -> serving.dispatcher.callResult(call, answer.result)
            is ClientAnswer.Failed -> serving.dispatcher.callError(call, answer.error)
        }

    private sealed interface Step {
        data object Tick : Step

        data object Left : Step

        class Answered(
            val answer: ClientAnswer,
        ) : Step
    }
}

private val INTERNAL = JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error")
private const val PROGRESS = "notifications/progress"
