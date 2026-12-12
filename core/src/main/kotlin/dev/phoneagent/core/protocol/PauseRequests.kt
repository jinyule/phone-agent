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
 * tasks' lock. A request already applying keeps the driver gated until it has requested the task
 * to stop and refused its queued calls. The request count includes withdrawn requests.
 */
internal class PauseRequests {
    private data class Requests(
        val asked: Long = 0,
        val pending: Set<Long> = emptySet(),
        val applying: Long? = null,
    )

    private val requests = MutableStateFlow(Requests())
    private val pausedFlow = MutableStateFlow(false)

    val paused: StateFlow<Boolean> = pausedFlow.asStateFlow()

    /** How many pauses were asked for so far: it grows as one is [ask]ed for, and never goes down. */
    val asked: Long get() = requests.value.asked

    /** Whether a pause is pending. */
    val pending: Boolean get() = requests.value.pending.isNotEmpty()

    /** Counts the request and returns its number for [begin] and [done]. */
    fun ask(): Long =
        requests
            .updateAndGet {
                val next = it.asked + 1
                it.copy(asked = next, pending = it.pending + next)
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

    @Synchronized
    fun allow() {
        requests.update { it.copy(pending = setOfNotNull(it.applying)) }
        pausedFlow.value = false
    }

    /** A request went through, was withdrawn or was cancelled. */
    fun done(request: Long) {
        requests.update {
            it.copy(
                pending = it.pending - request,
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
