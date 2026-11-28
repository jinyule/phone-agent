package dev.phoneagent.core.model

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import okhttp3.Interceptor
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import kotlin.coroutines.CoroutineContext

/**
 * An I/O dispatcher that runs each block on the dispatching thread, then [afterBlock], and only then
 * returns. The block has ended before its caller could suspend, as when a read on a real I/O thread
 * wins that race: `withContext` hands back the block's result without suspending, so the caller
 * passes no point where its cancellation is checked. [afterBlock] runs inside that window.
 */
internal class FinishFirst(
    private val afterBlock: () -> Unit,
) : CoroutineDispatcher() {
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        block.run()
        afterBlock()
    }
}

/**
 * How [call] on the model [make] builds ends when the reply it reads stops before its terminal
 * event. [make] gets the I/O dispatcher to build the model with ([FinishFirst]) and an interceptor
 * to add to its client ([WatchedBodies]). With [cancel], the caller is cancelled as soon as the read
 * that found the end of the body has ended, before that read's dispatch returns. Fails unless the
 * reply was read to its end.
 */
internal suspend fun cutReplyEnd(
    cancel: Boolean,
    make: (io: CoroutineDispatcher, watch: Interceptor) -> ChatModel,
    call: suspend (ChatModel) -> ChatResponse,
): Throwable {
    val watched = WatchedBodies()
    lateinit var caller: Job
    val model = make(FinishFirst { if (cancel && watched.ended) caller.cancel() }, watched)
    // A failure of the call reaches only its await(), which returns it.
    return supervisorScope {
        val running = async(start = CoroutineStart.LAZY) { call(model) }
        caller = running
        val ended = assertThrows<Throwable> { running.await() }
        assertTrue(watched.ended, "the reply was read to its end")
        ended
    }
}
