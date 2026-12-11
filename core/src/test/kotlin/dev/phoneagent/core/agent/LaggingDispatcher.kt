@file:OptIn(InternalCoroutinesApi::class)

package dev.phoneagent.core.agent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.CoroutineContext

/**
 * Dispatches like the test dispatcher, in virtual time, except that once [holdNext] is set the
 * next block it is given runs [lagMs] later: a coroutine woken up then runs late.
 */
internal class LaggingDispatcher(
    private val test: TestScope,
    private val lagMs: Long,
    private val inner: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler),
) : CoroutineDispatcher(),
    Delay by (inner as Delay) {
    var holdNext = false

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (!holdNext) return inner.dispatch(context, block)
        holdNext = false
        test.launch {
            // Qualified: inside a Delay, the bare name is the interface's own method.
            kotlinx.coroutines.delay(lagMs)
            inner.dispatch(context, block)
        }
    }
}
