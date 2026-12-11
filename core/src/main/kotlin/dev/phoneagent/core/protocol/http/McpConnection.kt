package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.protocol.JsonRpc
import dev.phoneagent.core.protocol.JsonRpcError
import dev.phoneagent.core.protocol.JsonRpcId
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.protocol.McpOutcome
import dev.phoneagent.core.protocol.McpPost
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What every connection of one server shares, and the calls being streamed (for legacy
 * cancellation). [submit] queues a call: [ClientTasks.submit].
 */
internal class Serving(
    val config: ToolServerConfig,
    val gate: Gate,
    val dispatcher: McpDispatcher,
    val submit: suspend (McpOutcome.Call) -> ClientCall,
    val texts: ClientTexts,
    val time: TimeSource.WithComparableMarks,
) {
    private val streaming = mutableMapOf<JsonRpcId, MutableList<ClientCall>>()

    /** [call] is streamed as the answer to request [id]; other calls may be too, under the same id. */
    @Synchronized
    fun streams(
        id: JsonRpcId,
        call: ClientCall,
    ) {
        streaming.getOrPut(id) { mutableListOf() } += call
    }

    /** [call]'s stream ended. */
    @Synchronized
    fun streamed(
        id: JsonRpcId,
        call: ClientCall,
    ) {
        streaming.computeIfPresent(id) { _, calls -> calls.apply { remove(call) }.takeIf { it.isNotEmpty() } }
    }

    /**
     * The call streamed as the answer to request [id] when it is the only one; `null` when there
     * is none or several. A legacy id is unique per client only, and a cancellation names no
     * client (it is another POST, on another connection): cancelling none beats cancelling
     * another client's call. The others still end by closing their streams, or on the phone.
     */
    @Synchronized
    fun streamedAs(id: JsonRpcId): ClientCall? = streaming[id]?.singleOrNull()
}

/**
 * One connection of the MCP server: requests one after another (keep-alive), each read, checked
 * ([Gate]), dispatched ([McpDispatcher]) and answered before the next is read. A request refused
 * before dispatch is answered without a body (but a header value with a character no header may
 * hold, whose 400 carries a JSON-RPC `HeaderMismatch`, [INVALID_VALUE]) and closes the
 * connection; so does one whose next request came along before it was answered (no pipelining,
 * D15). A `tools/call` is answered by [CallStream], and the connection closes after it. A legacy
 * `notifications/cancelled` gives up the call streamed for that request id, unless several are
 * ([Serving.streamedAs]).
 */
internal class McpConnection(
    private val connection: Connection,
    private val serving: Serving,
) {
    private val config = serving.config
    private val inbound = Inbound(connection, serving.time)
    private val outbound = Outbound(connection, config.writeDeadline)
    private val calls = CallStream(inbound, outbound, serving)

    /** Serves requests until one ends the connection, then closes it. */
    suspend fun serve() {
        try {
            var idle = config.headerDeadline
            while (exchange(idle)) idle = config.keepAlive
        } finally {
            connection.close()
        }
    }

    /** One request and its answer: whether the connection stays open for another. */
    private suspend fun exchange(idle: Duration): Boolean =
        when (val read = inbound.head(idle, config.headerDeadline)) {
            Gone -> false
            is Refusal -> refuse(read)
            is HeadRead.Bytes -> parsed(HttpHead.parse(read.bytes))
        }

    private suspend fun parsed(parse: HeadParse): Boolean =
        when (parse) {
            is Refusal -> refuse(parse)
            is HttpHead -> admitted(parse, serving.gate.admit(parse))
        }

    private suspend fun admitted(
        head: HttpHead,
        admission: Admission,
    ): Boolean =
        when (admission) {
            is Refusal -> {
                refuse(admission)
            }

            is Admitted -> {
                if (head.joined(EXPECT).equals(CONTINUE, ignoreCase = true)) outbound.send(Responses.CONTINUE)
                read(head, inbound.body(admission.length, config.bodyDeadline))
            }
        }

    private suspend fun read(
        head: HttpHead,
        body: BodyRead,
    ): Boolean =
        when (body) {
            Gone -> false
            is Refusal -> refuse(body)
            is BodyRead.Bytes -> !inbound.buffered() && dispatch(head, body.bytes)
        }

    private suspend fun dispatch(
        head: HttpHead,
        body: ByteArray,
    ): Boolean {
        val text = utf8(body)
        val post = text?.let { McpPost(head.joined(VERSION), head.joined(METHOD), head.joined(NAME), it) }
        val close = head.values(CONNECTION).any { value -> value.split(',').any { it.trim().equals(CLOSE, true) } }
        val answer =
            when (val outcome = if (post == null) NOT_UTF8 else serving.dispatcher.handle(post)) {
                is McpOutcome.Reply -> {
                    Responses.json(outcome.status, outcome.body, close)
                }

                McpOutcome.Accepted -> {
                    Responses.accepted(close)
                }

                is McpOutcome.Cancel -> {
                    serving.streamedAs(outcome.requestId)?.cancel()
                    Responses.accepted(close)
                }

                is McpOutcome.Call -> {
                    calls.stream(outcome)
                    null
                }
            }
        return answer != null && outbound.send(answer) && !close
    }

    /** Turns the connection away: the server has no room for it (503), then closes it. */
    suspend fun turnAway() {
        try {
            refuse(Refusal(SERVICE_UNAVAILABLE, "Retry-After" to "1"))
        } finally {
            connection.close()
        }
    }

    /**
     * Answers [refusal], then ends the output and reads what the client still sends for a moment:
     * closing with unread bytes would reset the connection and could lose the answer.
     */
    private suspend fun refuse(refusal: Refusal): Boolean {
        if (outbound.send(Responses.refusal(refusal))) {
            connection.endOutput()
            inbound.drain(LINGER)
        }
        return false
    }
}

private fun utf8(bytes: ByteArray): String? =
    try {
        Charsets.UTF_8
            .newDecoder()
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (
        @Suppress("SwallowedException") malformed: CharacterCodingException,
    ) {
        // Answered as a parse error: a body that is not UTF-8 is not JSON.
        null
    }

private val NOT_UTF8 =
    McpOutcome.Reply(BAD_REQUEST, JsonRpc.error(null, JsonRpcError(JsonRpcError.PARSE_ERROR, "Parse error")))
private val VERSION = McpPost.VERSION_HEADER.lowercase()
private val METHOD = McpPost.METHOD_HEADER.lowercase()
private val NAME = McpPost.NAME_HEADER.lowercase()
private const val CONNECTION = "connection"
private const val CLOSE = "close"
private const val EXPECT = "expect"
private const val CONTINUE = "100-continue"
private val LINGER = 1.seconds
