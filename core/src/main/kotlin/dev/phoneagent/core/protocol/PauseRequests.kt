package dev.phoneagent.core.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * The pauses the user on the phone asked for ([ClientTasks.pause]): how many so far, and whether
 * one is pending (asked for, and neither through, having had the tasks' lock, nor cancelled). A
 * pause counts from the moment of [ask]: from then on, the calls that get the tasks' lock
 * are refused, the driver hands out no call queued in the task ([ClientDriver]), and the phone's
 * task slot is not given to the computer. [allow] withdraws every request still waiting for the
 * tasks' lock that the user's stop asked for ([PauseSource.STOP]); one a command on the phone
 * asked for ([PauseSource.COMMAND]) stays pending and goes through. A request already applying
 * keeps the driver gated until it has requested the task to stop and refused its queued calls.
 * The request count includes withdrawn requests. Paused from the start when [pausedAtStart]: no
 * request is pending then, nor counted, and [allow] lets calls go as for any pause.
 */
internal class PauseRequests(
    pausedAtStart: Boolean = false,
) {
    private data class Requests(
        val asked: Long = 0,
        val pending: Set<Long> = emptySet(),
        /** The pending requests [allow] does not withdraw ([PauseSource.COMMAND]). */
        val kept: Set<Long> = emptySet(),
        val applying: Long? = null,
    )

    private val requests = MutableStateFlow(Requests())
    private val pausedFlow = MutableStateFlow(pausedAtStart)

    val paused: StateFlow<Boolean> = pausedFlow.asStateFlow()

    /** How many pauses were asked for so far: it grows as one is [ask]ed for, and never goes down. */
    val asked: Long get() = requests.value.asked

    /** Whether a pause is pending. */
    val pending: Boolean get() = requests.value.pending.isNotEmpty()

    /** Counts the request of [source] and returns its number for [begin] and [done]. */
    fun ask(source: PauseSource = PauseSource.STOP): Long =
        requests
            .updateAndGet {
                val next = it.asked + 1
                val kept = if (source == PauseSource.COMMAND) it.kept + next else it.kept
                it.copy(asked = next, pending = it.pending + next, kept = kept)
            }.asked

    /** Applies a pause under the tasks' lock if the user has not since allowed calls. */
    @Synchronized
    fun begin(request: Long): Boolean {
        if (request !in requests.value.pending) return false
        requests.update { it.copy(applying = request) }
        markPaused()
        return true
    }

    /** A run stopped directly by the user also pauses the server. */
    fun markPaused() {
        pausedFlow.value = true
    }

    /**
     * The user allows calls again: the requests of [PauseSource.STOP] waiting for the lock are
     * withdrawn. Those of [PauseSource.COMMAND] stay pending, and pause again as they go through.
     */
    @Synchronized
    fun allow() {
        requests.update { it.copy(pending = it.kept + setOfNotNull(it.applying)) }
        pausedFlow.value = false
    }

    /** A request went through, was withdrawn or was cancelled. */
    fun done(request: Long) {
        requests.update {
            it.copy(
                pending = it.pending - request,
                kept = it.kept - request,
                applying =
                    it.applying.takeUnless { applying ->
                        applying == request
                    },
            )
        }
    }

    /** Returns once no pause is pending. */
    suspend fun awaitNone() {
        requests.first { it.pending.isEmpty() }
    }
}

/** What asked for a pause of the computer's calls ([ClientTasks.pause]). */
public enum class PauseSource {
    /**
     * The user stopped or paused the computer (the pause button, the stop of its task): allowing
     * the computer again ([ClientTasks.allow]) withdraws the pause while it waits for the tasks'
     * lock.
     */
    STOP,

    /**
     * The user gave the phone a command of their own while the computer's task was shown: the
     * phone takes over, and stops that task's run itself once the pause returns. Allowing the
     * computer again does not withdraw it; it goes through, and the computer is paused by it.
     */
    COMMAND,
}
