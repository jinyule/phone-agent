package dev.phoneagent.core.model

import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import okhttp3.Interceptor
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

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
 * How [call] on the model [make] builds ends when the reply it reads ends cut or malformed. [make] gets
 * the I/O dispatcher to build the model with ([FinishFirst]) and an interceptor to add to its client
 * ([WatchedBodies]). With [cancelWith], the caller is cancelled with it as soon as a read has ended
 * that brought the body [at] where it holds (by default, the read that found the end of the body),
 * before that read's dispatch returns. Fails unless the body was read that far, and no further when
 * [at] says so.
 */
internal suspend fun cutReplyEnd(
    cancelWith: CancellationException?,
    at: (WatchedBodies) -> Boolean = { it.ended },
    make: (io: CoroutineDispatcher, watch: Interceptor) -> ChatModel,
    call: suspend (ChatModel) -> ChatResponse,
): Throwable {
    val watched = WatchedBodies()
    lateinit var caller: Job
    val model = make(FinishFirst { if (cancelWith != null && at(watched)) caller.cancel(cancelWith) }, watched)
    // A failure of the call reaches only its await(), which returns it.
    return supervisorScope {
        val running = async(start = CoroutineStart.LAZY) { call(model) }
        caller = running
        val ended = assertThrows<Throwable> { running.await() }
        assertTrue(at(watched), "the reply was read as far as the cell asks")
        ended
    }
}

/** Where a read has brought [body] once the client has all of it and has not found its end yet. */
internal fun received(body: String): (WatchedBodies) -> Boolean {
    val size = body.encodeToByteArray().size.toLong()
    return { it.given == size && !it.ended }
}

/**
 * The cancellation a caller is cancelled with, to tell it from any other. Never copied (the coroutines
 * debug mode copies exceptions to recover stack traces), so it is compared by identity.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CallerGone :
    CancellationException("the caller is gone"),
    CopyableThrowable<CallerGone> {
    override fun createCopy(): CallerGone? = null
}
