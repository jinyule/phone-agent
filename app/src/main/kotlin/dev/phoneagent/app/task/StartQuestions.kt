package dev.phoneagent.app.task

import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select

/** What a question before a task starts is about; each [StartCheck] asks about its own. */
internal enum class StartTopic {
    /** The task would run on the main display, in front of the user, for want of an agent display. */
    MAIN_DISPLAY,
}

/** An answer to a question before a task starts. */
internal enum class StartOption {
    /** Start the task as planned. */
    CONTINUE,

    /** Do not start it. */
    CANCEL,
}

/** What an answer does to the start. */
internal enum class StartOutcome {
    /** The start goes on, to the next check. */
    GO,

    /** The start ends; no session is made. */
    CANCEL,

    /** The same check asks again, as things may have changed. */
    ASK_AGAIN,
}

/**
 * What to ask: about [topic], with the [options] the user may answer; [reason] is why there is no
 * agent display, for [StartTopic.MAIN_DISPLAY].
 */
internal data class StartAsk(
    val topic: StartTopic,
    val options: List<StartOption>,
    val reason: SurfaceUnavailableReason? = null,
)

/** A question asked before a task starts: [ask], told apart from the questions before it by [id]. */
internal data class StartQuestion(
    val id: Long,
    val ask: StartAsk,
)

/**
 * One check before a task starts, after its plan is made and before its session is: it may ask the
 * user one question, and says what the answer does.
 */
internal interface StartCheck {
    /** What to ask before a task runs where [plan] puts it; `null` for nothing. */
    suspend fun question(plan: SurfacePlan): StartAsk?

    /** What [option], the user's answer to this check's question, does to the start. */
    suspend fun answered(option: StartOption): StartOutcome =
        when (option) {
            StartOption.CONTINUE -> StartOutcome.GO
            StartOption.CANCEL -> StartOutcome.CANCEL
        }
}

/**
 * A task that would run on the main display for want of an agent display asks first: the user is
 * in front of the screen it operates. One the user put there by choice, or that was not asked for
 * an agent display, asks nothing.
 */
internal object MainDisplayCheck : StartCheck {
    override suspend fun question(plan: SurfacePlan): StartAsk? {
        val reason = (plan as? SurfacePlan.Main)?.reason ?: return null
        return StartAsk(StartTopic.MAIN_DISPLAY, listOf(StartOption.CONTINUE, StartOption.CANCEL), reason)
    }
}

/** The user said no to a question before the task started: no task, and no problem to show. */
internal class StartCancelledException : Exception("the user cancelled the start")

/**
 * The questions asked before a task starts, one at a time, and whether that start was stopped: the
 * controller [begin]s each start and a stop [cancel]s it; the launcher [ask]s and waits, and makes
 * sure the start goes on ([ensureGoing]) before it makes the session; the chat shows [current] and
 * [answer]s it. Called on one thread, like the controller.
 */
internal class StartQuestions {
    private val asked = MutableStateFlow<StartQuestion?>(null)

    /** The question waiting for its answer, `null` for none. */
    val current: StateFlow<StartQuestion?> = asked.asStateFlow()

    private var reply: CompletableDeferred<StartOption>? = null
    private var count = 0L

    /** Completed once the start under way is [cancel]led; a new one as the next start [begin]s. */
    private var cancelled = CompletableDeferred<Unit>()

    /** A new start: a [cancel] of the one before no longer counts. */
    fun begin() {
        cancelled = CompletableDeferred()
    }

    /** Throws [StartCancelledException] once the start under way was [cancel]led. */
    fun ensureGoing() {
        if (cancelled.isCompleted) throw StartCancelledException()
    }

    /**
     * Waits until each of [work] has ended, however it ended; throws [StartCancelledException] as
     * soon as the start under way is [cancel]led, [work] left as it is.
     */
    suspend fun waitFor(work: Collection<Job>) {
        val stopped = cancelled
        work.forEach { job ->
            select {
                stopped.onAwait {}
                job.onJoin {}
            }
            ensureGoing()
        }
    }

    /**
     * Asks [ask] and returns the answer; a question [cancel]led is answered [StartOption.CANCEL].
     * Once the start was cancelled, asks nothing and throws [StartCancelledException].
     */
    suspend fun ask(ask: StartAsk): StartOption {
        ensureGoing()
        val answer = CompletableDeferred<StartOption>()
        reply = answer
        asked.value = StartQuestion(++count, ask)
        try {
            return answer.await()
        } finally {
            reply = null
            asked.value = null
        }
    }

    /** Answers question [id] with [option]; `false` when it is no longer asked or does not offer it. */
    fun answer(
        id: Long,
        option: StartOption,
    ): Boolean {
        val question = asked.value
        if (question == null || question.id != id || option !in question.ask.options) return false
        return reply?.complete(option) == true
    }

    /**
     * Cancels the start under way: the question asked now, if any, is answered
     * [StartOption.CANCEL], and until the next [begin] no question is asked and the start does not
     * go on ([ensureGoing]).
     */
    fun cancel() {
        cancelled.complete(Unit)
        reply?.complete(StartOption.CANCEL)
    }
}
