package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.SessionWriters
import dev.phoneagent.core.session.SurfaceOp
import dev.phoneagent.core.session.TurnEndReason
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

/** What the parts of one task's loop share. Only the driver coroutine mutates turn state. */
internal class LoopContext(
    val setup: AgentSetup,
    val log: LoopLog,
    val inbox: Inbox,
    private val phaseFlow: MutableStateFlow<Phase>,
    private val events: MutableSharedFlow<LoopEvent>,
    /** No user is watching (from `task/start`, fixed for the task): prompts are unavailable. */
    val unattended: Boolean,
) {
    val sessionId: SessionId get() = log.sessionId
    val config: LoopConfig get() = setup.config
    val texts: LoopTexts get() = setup.config.texts

    /** The phase this runtime shows; the loop's parts change it only through [show]. */
    val phase: StateFlow<Phase> = phaseFlow

    /** Publishes [event] to observers without ever suspending (slow collectors lose the oldest). */
    fun emit(event: LoopEvent) {
        events.tryEmit(event)
    }

    /**
     * Shows [shown], unless this runtime shows [Phase.Stopped] already: a stop that ran out of
     * time shows it while the driver may still go on (see [AgentLoop]), and the phase stays.
     */
    fun show(shown: Phase) {
        phaseFlow.update { if (it is Phase.Stopped) it else shown }
    }
}

/** The running turn. */
internal class TurnState(
    val turn: Int,
) {
    var step: Int = 0
    var attempt: Int = 0
    var continuations: Int = 0

    /** The attempt in flight, until it records its own outcome; an abnormal end records its prefix. */
    var streaming: Streaming? = null
}

/** What attempt [attempt] of [info] delivered so far. */
internal class Streaming(
    private val attempt: Int,
    private val info: ModelInfo,
) {
    private val text = StringBuilder()

    /** What was delivered, as text. */
    val delivered: String get() = text.toString()

    fun add(delta: Delta) {
        if (delta is Delta.Text) text.append(delta.text)
    }

    /** The delivered text as an interrupted `assistant/message`, or `null` when nothing was delivered. */
    fun interrupted(): AssistantMessage? =
        if (text.isEmpty()) {
            null
        } else {
            AssistantMessage(
                attempt,
                info.provider,
                info.model,
                listOf(Part.Text(delivered)),
                stopReason = null,
                interrupted = true,
            )
        }
}

/** How a turn ends normally. */
internal class TurnEnd(
    val reason: TurnEndReason,
    val detail: String? = null,
)

/** The phase a task settles in after a turn ended for [reason] (or before any turn: `null`). */
internal fun phaseAfter(reason: TurnEndReason?): Phase =
    if (reason == TurnEndReason.COMPLETED || reason == TurnEndReason.END_NOT_DONE) Phase.Done else Phase.Idle

/**
 * The task's session store, as the loop writes it: every append is published as
 * [LoopEvent.Recorded]. After a write or flush failure the store refuses writes; [reopen] replaces
 * it with a freshly opened one (which repairs a torn last line) so the failure can be recorded.
 * Every store it opens writes as the first one's writer generation (`SessionWriters`): once that
 * generation is fenced, given up ([abandon]) or taken over by a later run, nothing more is written
 * through any of them.
 */
internal class LoopLog(
    private val setup: AgentSetup,
    store: SessionStore,
    private val onRecord: (SessionRecord) -> Unit,
) {
    @Volatile
    private var store: SessionStore = store

    /** Seq of the last record. */
    val lastSeq: Long get() = store.lastSeq

    /** The session this log belongs to. */
    val sessionId: SessionId get() = store.header.sessionId

    suspend fun append(
        event: SessionEvent,
        surfaceOp: SurfaceOp = SurfaceOp.Append,
        sources: List<Long> = emptyList(),
    ): SessionRecord = store.append(event, surfaceOp, sources).also(onRecord)

    suspend fun flush(): Unit = store.flush()

    suspend fun records(): List<SessionRecord> = store.records()

    /** Closes the store; a failure to close is ignored because the log is being given up anyway. */
    suspend fun close() {
        closeQuietly(store)
    }

    private suspend fun closeQuietly(closing: SessionStore) {
        try {
            closing.close()
        } catch (ignored: IOException) {
            // Closing only releases the handle; everything appended is already with the OS.
        }
    }

    /**
     * Gives the log up (`SessionStore.abandon`): its writer generation is fenced, so the write in
     * flight ends, nothing written after this call reaches the log, and [reopen] opens it no more.
     * Never waits.
     */
    fun abandon() {
        store.abandon()
    }

    /**
     * Closes the current store and opens the log again in its writer generation; `false` when it
     * cannot be opened or the generation was fenced before or while it opened (a store opened
     * meanwhile is closed, not used; any write through it would be refused anyway).
     */
    suspend fun reopen(): Boolean {
        val writer = store.writer
        if (writer.revoked != null) return false
        close()
        val opened = openAgain(writer)
        val fenced = writer.revoked != null
        when {
            opened == null -> Unit
            fenced -> closeQuietly(opened)
            else -> store = opened
        }
        return opened != null && !fenced
    }

    /** Opens the log again as [writer]; `null` when it cannot be opened. */
    private suspend fun openAgain(writer: SessionWriters.Writer): SessionStore? =
        try {
            SessionStore.reopen(writer, setup.files, setup.clock).store
        } catch (ignored: IOException) {
            // Storage itself is failing, or the generation was fenced: nothing more can be
            // recorded; the next open repairs the log.
            null
        }
}
