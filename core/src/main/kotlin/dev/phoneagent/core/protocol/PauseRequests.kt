package dev.phoneagent.core.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The pauses the user on the phone asked for ([ClientTasks.pause]): how many so far, and whether
 * one is pending (asked for, and neither through, having had the tasks' lock, nor cancelled). A
 * pause counts from the moment it is [ask]ed for: from then on, the calls that get the tasks' lock
 * are refused, the driver hands out no call queued in the task ([ClientDriver]), and the phone's
 * task slot is not given to the computer. The one record of them all: both counts change together,
 * in one step, so every reader sees a pause asked for as counted and pending alike. Read on any
 * thread.
 */
internal class PauseRequests {
    /** [asked] pauses so far, [pending] of them pending. */
    private class Count(
        val asked: Long,
        val pending: Int,
    )

    private val count = MutableStateFlow(Count(asked = 0, pending = 0))

    /** How many pauses were asked for so far: it grows as one is [ask]ed for, and never goes down. */
    val asked: Long get() = count.value.asked

    /** Whether a pause is pending. */
    val pending: Boolean get() = count.value.pending > 0

    /** A pause is asked for: counted, and pending from now on, until [done]. */
    fun ask() {
        count.update { Count(it.asked + 1, it.pending + 1) }
    }

    /** One pause [ask]ed for went through or was cancelled: no longer pending (the others still are), still counted. */
    fun done() {
        count.update { Count(it.asked, it.pending - 1) }
    }

    /** Returns once no pause is pending. */
    suspend fun awaitNone() {
        count.first { it.pending == 0 }
    }
}
