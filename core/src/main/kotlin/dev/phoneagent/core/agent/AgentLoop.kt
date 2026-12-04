package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.IntentResolver
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.AppCatalog
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.session.InboxEntry
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.PolicyRulesRecorded
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.tool.ToolRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * What one task's loop runs with. A data class so variants are one `copy` away.
 *
 * @property taskId the task; every tool call carries it.
 * @property files the session directory (log and blobs).
 * @property plan the request plan every attempt starts from (`request` interceptors may change any
 *   of it; the runtime then asks the plan's model to `prepare` the settings). Its model is built
 *   for this session: the adapter's `BlobSource` reads [files]' blobs, so each session gets its
 *   own `ChatModel`.
 * @property registry the tools; only visible ones can be called.
 * @property policy the safety engine, the last guard of `toolPreExecute`.
 * @property intents resolves what a call would do, for the policy.
 * @property screen the task's surface, or `null` when it has none (phone tools then report errors).
 * @property surfaces moves the task to the user for handoffs; `null` in main-display mode, where the
 *   user acts on the screen the task already uses.
 * @property apps installed apps for `phone_apps` and launching by name, or `null` when missing.
 * @property clock timestamps of log records and card expiry.
 * @property config limits, timeouts and loop texts (the security level and attendance are not
 *   configuration: they come from the log, `task/start` and `task/level-changed`).
 * @property interceptors the extensions at the fixed points.
 * @property timeSource measures tool timeouts (virtual time in tests).
 * @property rules the rules [policy] judges with, recorded at the start of every run: right after
 *   `task/start` and right after each `session/resumed`; `null` records none. The product assembly
 *   always gives them.
 */
public data class AgentSetup(
    val taskId: TaskId,
    val files: SessionFiles,
    val plan: RequestPlan,
    val registry: ToolRegistry,
    val policy: PolicyEngine,
    val intents: IntentResolver,
    val screen: ScreenPort? = null,
    val surfaces: SurfaceManager? = null,
    val apps: AppCatalog? = null,
    val clock: Clock = Clock.System,
    val config: LoopConfig = LoopConfig(),
    val interceptors: Interceptors = Interceptors(),
    val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    val rules: PolicyRulesRecorded? = null,
)

/**
 * The [TaskRuntime] of phase1 §3.7–§3.9: a driver coroutine runs turns from the inbox, each turn
 * runs steps (see [Steps]), and every fact goes to the session log first.
 *
 * Concurrency: input methods only enqueue; an intake coroutine records them (`inbox/spliced`) in
 * order, then wakes the driver (followup, steer) or not (inject); a steer also cancels an
 * in-flight model request. Everything else runs on the driver coroutine, launched in the scope
 * given to [start] or [resume]; cancelling that scope stops the task with [StopCause.SHUTDOWN].
 *
 * Failure and stop: see [Driver]. Stopping (or cancelling the scope) cancels the driver; the
 * shutdown, in `NonCancellable` code, stops accepting input, waits for the intake to finish the
 * record in progress, then records itself whatever input was accepted and not yet recorded and
 * clears the inbox (so accepted input is recorded, then recorded as removed, never lost). Only
 * then it closes the turn, writes `task/stopped` last and closes the log, and shows
 * [Phase.Stopped]. This runtime then ignores all input; the task goes on, after any stop, in a
 * new runtime from [resume] on the same log.
 *
 * Deadline: a stop ends within [LoopConfig.stopDeadlineMs], counted from the first stop claimed
 * (by [stop]; by a log failure: [StopCause.ERROR]; by the shutdown itself when the driver ended on
 * an exception and nothing was claimed: [StopCause.SHUTDOWN]) or from the scope's cancellation,
 * whichever comes first, measured at that moment with [AgentSetup.timeSource] (a watch that runs
 * late waits only what is left). When the shutdown has not ended by then (a driver that ignores its cancellation, a
 * write or flush that hangs), the runtime gives up: its writer generation of the log is fenced
 * (`SessionStore.abandon`), so the write under way, if any, ends and nothing later is written, and
 * [phase] shows [Phase.Stopped] for good. The log then ends as a crash leaves it: the legal prefix
 * the stuck point left, stop records already written (inbox cleared, `turn/end`) kept, without
 * `task/stopped`; [resume] repairs it as it repairs a crash. The write under way stays this run's:
 * a [resume] while it is under way is refused (`SessionBusyException`), a later one reads the log
 * as it left it. Whatever was stuck goes on to its end and writes nothing more.
 */
public class AgentLoop private constructor(
    setup: AgentSetup,
    store: SessionStore,
    records: List<SessionRecord>,
    scope: CoroutineScope,
) : TaskRuntime {
    override val id: TaskId = setup.taskId

    private val eventFlow =
        MutableSharedFlow<LoopEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: SharedFlow<LoopEvent> = eventFlow.asSharedFlow()

    private val phaseFlow =
        MutableStateFlow(phaseAfter(records.mapNotNull { (it.event as? TurnEnded)?.reason }.lastOrNull()))
    override val phase: StateFlow<Phase> = phaseFlow.asStateFlow()

    private val log = LoopLog(setup, store) { eventFlow.tryEmit(LoopEvent.Recorded(it)) }
    private val inbox = Inbox.restore(records) { log.append(it) }
    private val loop =
        LoopContext(setup, log, inbox, phaseFlow, eventFlow, settingsOf(records).unattended)

    private val stopping = StopClaim(setup.timeSource)

    // Stopping: stop() claimed a cause, or the scope was cancelled (SHUTDOWN, claimed later).
    private val prompts: Prompts = Prompts(loop) { stopping.stopped || driverJob.isCancelled }
    private val intake = Intake(inbox, { log.append(it) }) { stop(StopCause.ERROR) }
    private val driver: Driver =
        Driver(
            loop,
            prompts,
            intake,
            records.mapNotNull { (it.event as? TurnStarted)?.turn }.lastOrNull() ?: 0,
            stopping,
        )

    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val shutDownDone = CompletableDeferred<Unit>()

    /**
     * How this runtime ended, claimed once by whichever comes first: its shutdown or the stop
     * deadline. Only the claimer shows [Phase.Stopped]; the other one does nothing.
     */
    private val ended = AtomicReference<StopEnding?>(null)

    /** How this runtime ended: `null` while it runs or stops. */
    internal val ending: StopEnding? get() = ended.get()
    private val intakeJob: Job
    private val driverJob: Job

    init {
        val loopScope = CoroutineScope(scope.coroutineContext + job)
        val deadlineMs = setup.config.stopDeadlineMs
        // Undispatched: inside its `try` at once, so a cancelled scope always starts the deadline.
        loopScope.launch(start = CoroutineStart.UNDISPATCHED) { watchStop(deadlineMs) }
        intakeJob = loopScope.launch { intake.run() }
        // Undispatched: the driver is inside its `try` before anything can cancel it, so a stop
        // always reaches the shutdown.
        driverJob =
            loopScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    driver.drive()
                } finally {
                    withContext(NonCancellable) { shutDown() }
                }
            }
    }

    override fun followup(input: UserInput) {
        submit(InboxQueue.NEXT_TURN, InboxEntry(InboxEntryKind.FOLLOWUP, input.parts), wake = true)
    }

    override fun steer(input: UserInput) {
        submit(InboxQueue.NEXT_STEP, InboxEntry(InboxEntryKind.STEER, input.parts), wake = true)
    }

    override fun inject(context: ContextInput) {
        submit(InboxQueue.NEXT_STEP, InboxEntry(InboxEntryKind.INJECT, context.parts, context.source), wake = false)
    }

    override fun changeLevel(level: SecurityLevel) {
        if (!stopping.stopped) intake.changeLevel(level)
    }

    override fun stop(cause: StopCause) {
        if (stopping.claim(cause)) driverJob.cancel()
    }

    override fun answer(
        promptId: PromptId,
        reply: UserReply,
    ): Boolean = prompts.answer(promptId, reply)

    private fun submit(
        queue: InboxQueue,
        entry: InboxEntry,
        wake: Boolean,
    ) {
        if (!stopping.stopped) intake.submit(queue, entry, wake)
    }

    /**
     * Ends this runtime (phase1 §3.7). The driver has returned; the intake stops accepting input
     * and is joined (it stops between two records), so from then on this is the only writer. In
     * order: the accepted input not recorded yet, the inbox cleared, the interrupted turn closed
     * (prefix, `prompt/withdrawn`, CANCELLED results, `step/end`, `turn/end(STOPPED)`), then
     * `task/stopped(cause)` and the log closed, so nothing can follow it. Shows [Phase.Stopped] even
     * when that fails, unless the deadline ended the runtime first ([watchStop]); after it every
     * write here is refused.
     */
    private suspend fun shutDown() {
        val cause = stopping.finalCause()
        try {
            intake.close()
            intakeJob.cancelAndJoin()
            intake.drain()
            clearInbox()
            driver.finish()
            recordStop(cause)
            log.close()
        } finally {
            if (ended.compareAndSet(null, StopEnding.CLOSED)) phaseFlow.value = Phase.Stopped(cause)
            shutDownDone.complete(Unit)
            job.complete()
        }
    }

    /**
     * Waits for the first stop claimed, or for the scope's cancellation; then gives the shutdown
     * what is left of [deadlineMs] counted from that moment ([StopClaim.stoppingFor], not from when
     * this runs again). When the shutdown has not ended by then, this ends the runtime, unless the
     * shutdown claimed the end first ([ended]; the two can meet at the same instant): the log is
     * fenced (the write under way ends, nothing later is written), and only then [Phase.Stopped]
     * shown. The order bears load: whoever sees Stopped may open the next run on this log at once,
     * and must find this one fenced already. A shutdown that ends later finds every write refused
     * and shows nothing.
     */
    private suspend fun watchStop(deadlineMs: Long) {
        try {
            stopping.await()
        } finally {
            withContext(NonCancellable) {
                val left = deadlineMs.milliseconds - stopping.stoppingFor()
                val closed = withTimeoutOrNull(left) { shutDownDone.await() } != null
                if (!closed && ended.compareAndSet(null, StopEnding.GIVEN_UP)) {
                    log.abandon()
                    phaseFlow.value = Phase.Stopped(stopping.finalCause())
                }
            }
        }
    }

    private suspend fun recordStop(cause: StopCause) {
        try {
            log.append(TaskStopped(cause))
            log.flush()
        } catch (ignored: SessionLogException) {
            // The log refuses writes since an earlier failure: the stop stays unrecorded and the
            // next open repairs the log like a crashed one.
        }
    }

    private suspend fun clearInbox() {
        try {
            inbox.clear()
        } catch (ignored: SessionLogException) {
            // The log refuses writes: the queued input cannot be recorded as cleared, and the
            // next open sees the log as it is.
        }
    }

    /** Starting and resuming tasks. */
    public companion object {
        private const val EVENT_BUFFER = 256
        private const val RESUMED_DETAIL = "the app stopped before this turn finished"

        /**
         * Starts task [AgentSetup.taskId] with a new session [sessionId] in [AgentSetup.files], running
         * in [scope], with the security level and attendance in [settings] (record 1, `task/start`;
         * from then on the log is their only source), then [AgentSetup.rules] (flushed). It is idle
         * until the first followup. Throws what `SessionStore.create` throws, and what appending or
         * flushing the rules throws; then it closes the log again.
         */
        public suspend fun start(
            setup: AgentSetup,
            sessionId: SessionId,
            settings: TaskStarted,
            scope: CoroutineScope,
        ): AgentLoop {
            val store = SessionStore.create(setup.files, sessionId, setup.taskId, settings, setup.clock)
            val handover = StoreHandover(store)
            try {
                setup.rules?.let { rules ->
                    store.append(rules)
                    store.flush()
                }
                return handover.to(AgentLoop(setup, store, store.records(), scope))
            } finally {
                handover.release()
            }
        }

        /**
         * Continues the task of the session in [AgentSetup.files] on a new runtime: after the
         * process ended, possibly mid-turn, or after any stop (no stop is final, D14). Repairs the
         * log first ([repairOf], in the order `SessionStore.open` lists): an open prompt is
         * withdrawn, calls without a result get NOT_STARTED without a `tool/started`, else
         * OUTCOME_UNKNOWN (observe first when it may have changed the phone), an open step and
         * turn end `FAILED`, an unfinished stop gets `task/stopped(ERROR)`; then `session/resumed`
         * and [AgentSetup.rules].
         * Nothing continues on its own: the task waits for the user's input, and queued input stays
         * queued until the next followup or steer, unless [afterStop]. Throws what
         * `SessionStore.open` throws, and [IllegalArgumentException] when the log belongs to another
         * task. When it throws or is cancelled after opening the log, it closes the log again.
         *
         * [afterStop]: the run before this one on the log was stopped in this process. Only the
         * caller knows that, and passes it only then: after the process ended, queued input stays
         * queued. With it, the input queued before that stop is dropped from both queues and
         * recorded so (`inbox/spliced`, after `session/resumed` and before any new input), as that
         * stop's shutdown records it: a stop given up at its deadline may have recorded nothing.
         */
        public suspend fun resume(
            setup: AgentSetup,
            scope: CoroutineScope,
            afterStop: Boolean = false,
        ): AgentLoop {
            val opened = SessionStore.open(setup.files, setup.clock)
            val handover = StoreHandover(opened.store)
            try {
                return handover.to(adopt(setup, opened, scope, afterStop))
            } finally {
                handover.release()
            }
        }

        /**
         * Repairs the reopened log of [opened], drops the queued input when [afterStop], and hands
         * its store to a new loop.
         */
        private suspend fun adopt(
            setup: AgentSetup,
            opened: SessionStore.Opened,
            scope: CoroutineScope,
            afterStop: Boolean,
        ): AgentLoop {
            val store = opened.store
            val owner = store.header.taskId
            require(
                owner == setup.taskId,
            ) { "session ${store.header.sessionId} belongs to task $owner, not ${setup.taskId}" }
            val repairs = repairOf(store.records(), RepairCause.FAILED, RESUMED_DETAIL, setup.config.texts)
            for (repair in repairs) store.append(repair.event, sources = repair.sources)
            store.append(SessionResumed(opened.log.truncatedTail?.bytes ?: 0))
            setup.rules?.let { store.append(it) }
            if (afterStop) Inbox.restore(store.records()) { store.append(it) }.clear()
            store.flush()
            return AgentLoop(setup, store, store.records(), scope)
        }
    }
}

/** How an [AgentLoop] ended. */
internal enum class StopEnding {
    /** Its shutdown ran to the end: the turn closed, `task/stopped` written (when the log took it), the log closed. */
    CLOSED,

    /** The stop deadline passed first: the log was fenced and left as a crash leaves it. */
    GIVEN_UP,
}

/** Owns a store until it is handed [to] a loop; [release] closes it if it never was. */
private class StoreHandover(
    private val store: SessionStore,
) {
    private var handedOver = false

    fun to(loop: AgentLoop): AgentLoop = loop.also { handedOver = true }

    /** Closes the store, even when cancelled, unless a loop owns it now. */
    suspend fun release() {
        if (!handedOver) withContext(NonCancellable) { store.close() }
    }
}
