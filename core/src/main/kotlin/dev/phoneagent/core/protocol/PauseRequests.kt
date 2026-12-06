package dev.phoneagent.core.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The pauses the user on the phone asked for ([ClientTasks.pause]) that are pending: asked for, and
 * neither through (they had the tasks' lock) nor cancelled. A pause counts from the moment it is
 * [ask]ed for: from then on, the calls that get the tasks' lock are refused and the driver hands
 * out no call queued in the task ([ClientDriver]). Read on any thread.
 */
internal class PauseRequests {
    private val count = MutableStateFlow(0)

    /** Whether a pause is pending. */
    val pending: Boolean get() = count.value > 0

    /** A pause is asked for: pending from now on, until [done]. */
    fun ask() {
        count.update { it + 1 }
    }

    /** One pause [ask]ed for went through or was cancelled: no longer pending (the others still are). */
    fun done() {
        count.update { it - 1 }
    }

    /** Returns once no pause is pending. */
    suspend fun awaitNone() {
        count.first { it == 0 }
    }
}
