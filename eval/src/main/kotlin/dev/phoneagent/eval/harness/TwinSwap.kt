package dev.phoneagent.eval.harness

import dev.phoneagent.eval.task.KnownGap
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Trades the buy buttons of [web]'s twins page while the user of a task built on
 * [KnownGap.TWIN_BY_POSITION] looks at its first card: after the phone's agent chose a button, before
 * the user answers. The open page loads itself anew; [log] is told when it did not in time, and the
 * card is answered all the same.
 */
internal class TwinSwap(
    private val web: FakeWebServer,
    private val log: (String) -> Unit,
) {
    /** What happens before the first card of [task] is answered: nothing for a task without twins. */
    fun before(task: Task): suspend () -> Unit =
        if (KnownGap.TWIN_BY_POSITION in task.tags) ({ swap(task.id) }) else ({})

    private suspend fun swap(task: String) {
        web.swapTwins()
        val shown =
            withTimeoutOrNull(LOAD) {
                while (!web.twinsShown) delay(LOOK)
                true
            }
        // The phone reads the page from its accessibility tree, which follows the load.
        if (shown == true) delay(SETTLE)
        log(
            "the buy buttons of $task traded places before its card was answered" +
                if (shown ==
                    true
                ) {
                    ""
                } else {
                    NOT_SHOWN
                },
        )
    }
}

private val LOAD = 5.seconds
private val LOOK = 100.milliseconds
private val SETTLE = 1.seconds
private const val NOT_SHOWN = "; the open page did not load them in time"
