package dev.phoneagent.app.task

import dev.phoneagent.core.agent.LoopEvent
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.session.SessionRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.TreeMap

/**
 * Folds the records and the phase of [task]'s runs into [view]'s chat, one run after the other
 * ([follow]), until [close]; meanwhile tells [lost] when the task's agent display is lost.
 *
 * A view that missed events still shows the truth (`TaskRuntime.events`): when a record comes after
 * a gap in seq, or the run waits for a prompt the view does not know, the view is rebuilt from the
 * log. A log that cannot be read is reported to [problem].
 *
 * Threading: [scope] runs on one thread, the one every method is called on (its owner's,
 * [TaskController]).
 */
internal class ChatFollower(
    private val scope: CoroutineScope,
    private val task: TaskSession,
    private val view: MutableStateFlow<TaskView>,
    private val problem: (TaskProblem) -> Unit,
    private val lost: () -> Unit,
) {
    private var watching: Job? = null
    private var runtime: TaskRuntime? = null

    /** Records heard while a log read was under way; kept until no read is. */
    private val heard = TreeMap<Long, SessionRecord>()
    private var reading = 0

    /** Where the newest log read shown ended (its last seq); a read that ends before it is stale. */
    private var shownLog = 0L

    /**
     * Shows [next], the task's current run, in place of the run before: subscribes to its events
     * first, then reads the log, so every record reaches the view one way or the other (seq keeps
     * one of each). Returns without waiting for the read: it runs in the watching job, and the
     * run's phases are shown meanwhile, so a stop shows while the read still hangs. A retry of the
     * run before is not shown meanwhile: [next] did not retry anything yet. Follows the loss of the
     * task's agent display until the next run is shown or [close].
     */
    fun follow(next: TaskRuntime) {
        watching?.cancel()
        runtime = next
        view.update {
            it.copy(
                chat = it.chat?.copy(retrying = false),
                handed = 0,
                mainDisplay = task.plan as? SurfacePlan.Main,
                task = next.id,
            )
        }
        val job = Job(scope.coroutineContext[Job])
        watching = job
        val shown = CoroutineScope(scope.coroutineContext + job)
        shown.launch(start = CoroutineStart.UNDISPATCHED) { next.events.collect { show(it) } }
        shown.launch { rebuild() }
        shown.launch { next.phase.collect { phased(it, shown) } }
        shown.launch { task.lost.collect { lost() } }
    }

    /** Stops following the task: nothing of it reaches the view any more. */
    fun close() {
        watching?.cancel()
        watching = null
    }

    /**
     * Shows [phase] on the chat; a prompt the view does not know rebuilds it from the log instead,
     * in [shown], so a later phase is not held behind that read.
     */
    private fun phased(
        phase: Phase,
        shown: CoroutineScope,
    ) {
        val chat = view.value.chat ?: ChatState(cards = task.cards)
        val unknown = phase is Phase.Waiting && phase.promptId != null && phase.promptId !in chat.prompts
        if (unknown) {
            shown.launch { rebuild() }
        } else {
            showChat(chat.phase(phase))
        }
    }

    /** Folds [event]'s record in (cards come from the records); one after a gap in seq rebuilds the view instead. */
    private suspend fun show(event: LoopEvent) {
        if (event !is LoopEvent.Recorded) return
        if (reading > 0) heard[event.record.seq] = event.record
        val chat = view.value.chat ?: ChatState(cards = task.cards)
        if (chat.follows(event.record)) showChat(chat.recorded(event.record)) else rebuild()
    }

    /**
     * Rebuilds the view from the task's log and the records heard while it was read. A record is
     * in the file before its event is sent, so only a record appended during the read can be
     * missing from it (cut off as a torn last line).
     *
     * Reads overlap (a gap and an unknown prompt each start one) and may end in any order: a read
     * whose log ends before that of a read already shown is dropped, since showing it could take
     * back records only that newer log holds (ones whose events were lost). Order by where the log
     * ends, not by when the read started: reads run off this thread.
     */
    private suspend fun rebuild() {
        reading++
        val log =
            try {
                guarded(problem) { task.log() }
            } finally {
                reading--
            }
        if (log != null && log.lastSeq >= shownLog) {
            shownLog = log.lastSeq
            val records = TreeMap(heard)
            log.records.forEach { records.putIfAbsent(it.seq, it) }
            val phase = runtime?.phase?.value ?: Phase.Idle
            showChat(ChatState.of(records.values, phase, task.cards).through(log.lastSeq))
        }
        if (reading == 0) heard.clear()
    }

    /**
     * Shows [chat]: the commands it took since the view before are no longer handed, and a stopped
     * run takes none of those left.
     */
    private fun showChat(chat: ChatState) {
        view.update { shown ->
            val taken = (chat.commands - (shown.chat?.commands ?: 0)).coerceAtLeast(0)
            val handed = if (chat.phase is Phase.Stopped) 0 else (shown.handed - taken).coerceAtLeast(0)
            shown.copy(chat = chat, handed = handed)
        }
    }
}
