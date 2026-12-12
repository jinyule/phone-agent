package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ScreenUnavailableException

/** A task's screen calls and handoff moves exclude each other until the holder's work ends. */
internal class TaskLeases {
    private class Hold(
        var next: (() -> Unit)? = null,
    )

    private val held = HashMap<TaskId, Hold>()

    fun forTask(task: TaskId): Lease = Lease(task)

    internal inner class Lease(
        private val task: TaskId,
    ) {
        /** Refused immediately when held. If supplied, [next] inherits the lease when the holder gives it up. */
        fun take(next: (() -> Unit)? = null): Boolean =
            synchronized(held) {
                val current = held[task]
                if (current == null) {
                    held[task] = Hold()
                    true
                } else {
                    if (next != null) {
                        check(current.next == null) { "the task already has a handoff to close" }
                        current.next = next
                    }
                    false
                }
            }

        /** Gives up ownership or passes it to the registered handoff close, which then owes a [give]. */
        fun give() {
            val next =
                synchronized(held) {
                    val current = checkNotNull(held[task])
                    current.next.also {
                        if (it == null) held.remove(task) else current.next = null
                    }
                }
            next?.invoke()
        }

        inline fun <T> use(call: () -> T): T {
            if (!take()) throw ScreenUnavailableException("the task's screen is in use by another call")
            try {
                return call()
            } finally {
                give()
            }
        }
    }
}
