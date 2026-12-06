package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.CredentialKind
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ReasoningLevel
import dev.phoneagent.core.model.RequestSettings
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.WireProfile
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The model of a task an MCP client drives: the computer is the model (D6, ADR
 * 2026-11-13-toolserver §2). Each reply is exactly one queued `tools/call`, so every call goes
 * through the unchanged loop, the PolicyEngine included, and its answer is its `tool/result`.
 *
 * [complete] first [release]s the call of the previous reply: by then the loop has recorded and
 * flushed its result. Then it waits for the next queued call and replies with it as the tool call
 * `mcp-<n>` (numbered from 1 in this driver, which serves one session). When none comes within
 * [idleMs], it replies with the final answer [idleText] instead and closes: that ends the turn, and
 * the task with it: it hands out no call any more, and [close] returns what was queued since. A
 * cancelled wait takes no call, so a call is never lost. [changes] moves on every hand-out, release
 * and close.
 *
 * A pause asked for ([pauses]) holds the queue: while one is pending, no queued call is handed out,
 * also at the idle deadline (the driver closes then, as with none queued). The pause, once it has
 * the tasks' lock, takes them out ([drain]) and answers them; one cancelled before lets the driver
 * go on, unless the idle deadline came while it was pending: [idleMs] counts that time too, so the
 * driver closed then and its calls are answered not run, also when the pause is cancelled after.
 * The pause is read under the driver's lock, as the call is taken out of the queue: a pause asked
 * for before that read keeps the call queued; a call taken before it is the running call, which
 * goes on (the pause stops its run).
 *
 * Failure: only a request [prepare] did not give the settings of is refused, with
 * [ModelError.InvalidRequest]; nothing else is ever thrown.
 */
internal class ClientDriver(
    vision: Boolean,
    private val idleMs: Long,
    private val idleText: String,
    private val queueLimit: Int,
    /** The pauses asked for that are pending: while one is, no queued call is handed out. */
    private val pauses: PauseRequests,
    /** Set whenever a call is queued or running, cleared once none is: the tasks' [ClientTasks.working]. */
    private val working: MutableStateFlow<Boolean>,
) : ChatModel {
    override val info: ModelInfo =
        ModelInfo(
            PROVIDER,
            MODEL,
            ModelProtocol.EXTERNAL,
            ModelCapabilities(
                tools = true,
                vision = vision,
                contextTokens = CONTEXT_TOKENS,
                reasoningLevels = emptyList(),
            ),
        )

    private val settings = RequestSettings(null, WireProfile(MAPPING_VERSION, CredentialKind.NONE))
    private val lock = Any()
    private val queue = ArrayDeque<QueuedCall>()
    private val arrivals = Channel<Unit>(Channel.CONFLATED)
    private val version = MutableStateFlow(0)
    private var taken: Taken? = null
    private var closed = false
    private var handedOut = 0

    /** Whether a call is queued or running; read and told to [working] holding [lock]. */
    private val busy: Boolean get() = queue.isNotEmpty() || taken != null

    /** A counter that moves whenever the running call or the closed state changes. */
    val changes: StateFlow<Int> = version.asStateFlow()

    override fun prepare(reasoning: ReasoningLevel?): RequestSettings = settings

    /**
     * Queues [call] behind the others; `false` when the queue is full. A driver that closed for
     * idleness still queues: whoever settles its run gets the call back from [close].
     */
    fun offer(call: QueuedCall): Boolean {
        val accepted =
            synchronized(lock) {
                (queue.size < queueLimit && queue.add(call)).also { if (it) working.value = busy }
            }
        arrivals.trySend(Unit)
        return accepted
    }

    /** Takes [call] out of the queue; `false` when it is not there (handed out, or never queued). */
    fun withdraw(call: QueuedCall): Boolean =
        synchronized(lock) {
            queue.remove(call).also { if (it) working.value = busy }
        }

    /** Whether calls are queued. */
    val hasQueued: Boolean get() = synchronized(lock) { queue.isNotEmpty() }

    /** The call handed out and not released yet, if any. */
    fun running(): QueuedCall? = synchronized(lock) { taken?.call }

    /** Whether the driver ended. */
    fun isClosed(): Boolean = synchronized(lock) { closed }

    /** Settles the running call as run: its result is in the log. Nothing when none runs. */
    fun release() {
        val released =
            synchronized(lock) {
                taken?.also {
                    taken = null
                    working.value = busy
                }
            } ?: return
        released.call.settle(Settled.Ran(released.id))
        version.update { it + 1 }
    }

    /** Takes every queued call out of the queue, the driver left as it is. Returns them. */
    fun drain(): List<QueuedCall> =
        synchronized(lock) {
            queue.toList().also {
                queue.clear()
                working.value = busy
            }
        }

    /** Ends the driver: it hands out no call any more. Returns the calls that were still queued. */
    fun close(): List<QueuedCall> {
        val queued =
            synchronized(lock) {
                closed = true
                queue.toList().also {
                    queue.clear()
                    working.value = busy
                }
            }
        arrivals.trySend(Unit)
        version.update { it + 1 }
        return queued
    }

    override suspend fun complete(
        request: ChatRequest,
        onDelta: (Delta) -> Unit,
    ): ChatResponse {
        if (request.wire != settings.wire) throw ModelError.InvalidRequest(null, "not a request this driver prepared")
        release()
        // After the idle wait, a call that came meanwhile still runs; else the driver closes.
        val next =
            withTimeoutOrNull(idleMs) { awaitCall() }
                ?: synchronized(lock) { (if (pauses.pending) null else take()).also { if (it == null) closed = true } }
        version.update { it + 1 }
        return if (next == null) {
            ChatResponse(listOf(Part.Text(idleText)), StopReason.END_TURN)
        } else {
            ChatResponse(listOf(Part.ToolCall(next.id, next.call.request.tool, next.call.args)), StopReason.TOOL_USE)
        }
    }

    /** The next queued call, once no pause is pending. */
    private suspend fun awaitCall(): Taken {
        while (true) {
            val held =
                synchronized(lock) {
                    val held = pauses.pending
                    if (!held) take()?.let { return it }
                    held
                }
            if (held) pauses.awaitNone() else arrivals.receive()
        }
    }

    /** Hands out the oldest queued call (holding [lock]). A closed driver is not asked again. */
    private fun take(): Taken? =
        queue.removeFirstOrNull()?.let {
            handedOut += 1
            Taken(it, ToolCallId("$CALL_PREFIX$handedOut")).also { next -> taken = next }
        }

    private class Taken(
        val call: QueuedCall,
        val id: ToolCallId,
    )
}

private val PROVIDER = ProviderId("mcp")
private val MODEL = ModelId("client")
private const val MAPPING_VERSION = 1
private const val CONTEXT_TOKENS = 1_000_000
private const val CALL_PREFIX = "mcp-"
