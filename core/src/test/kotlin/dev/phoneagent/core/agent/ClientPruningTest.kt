package dev.phoneagent.core.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** [withClientPruning]: where the two prunes go and what they share. */
class ClientPruningTest {
    @Test
    fun `the pressure prune goes after the steps already there, the overflow prune after the default recoveries`() {
        val config = PruneConfig(keepImages = 2, keepScreens = 5)
        val first = Interceptor<PreStepInput, PreStepResult> { input, chain -> chain.proceed(input) }
        val base = Interceptors(preStep = listOf(first))
        val pruning = base.withClientPruning(200_000, config)

        assertEquals(2, pruning.preStep.size)
        assertSame(first, pruning.preStep[0])
        val pressure = pruning.preStep[1] as PressurePrune
        assertEquals(120_000, pressure.pruneAboveTokens)
        assertEquals(
            listOf(RetryInterceptor::class, ReasoningDropRecovery::class, OverflowPrune::class),
            pruning.requestError.map { it::class },
        )
        assertEquals(base.requestError, pruning.requestError.dropLast(1), "the same default recoveries, first")
        val overflow = pruning.requestError.last() as OverflowPrune
        assertSame(config, pressure.config)
        assertSame(config, overflow.config)
        assertEquals(base, pruning.copy(preStep = base.preStep, requestError = base.requestError), "the rest as it was")
    }

    @Test
    fun `both prunes share the default configuration, after the recoveries a task chose`() {
        val retry = RetryInterceptor(maxRetries = 1)
        val pruning = Interceptors(requestError = listOf(retry)).withClientPruning(1_000)

        val pressure = pruning.preStep.single() as PressurePrune
        assertEquals(2, pruning.requestError.size)
        assertSame(retry, pruning.requestError[0])
        val overflow = pruning.requestError[1] as OverflowPrune
        assertEquals(600, pressure.pruneAboveTokens)
        assertEquals(PruneConfig(), pressure.config)
        assertSame(pressure.config, overflow.config)
    }

    @Test
    fun `the smallest window it takes is the first whose share is a whole token, and one less fails loudly`() {
        assertEquals(2, MIN_CONTEXT_TOKENS)
        val smallest = Interceptors().withClientPruning(MIN_CONTEXT_TOKENS)
        assertEquals(1, (smallest.preStep.single() as PressurePrune).pruneAboveTokens)
        assertThrows<IllegalArgumentException> { PressurePrune.forWindow(MIN_CONTEXT_TOKENS - 1) }
        val refused =
            assertThrows<IllegalArgumentException> { Interceptors().withClientPruning(MIN_CONTEXT_TOKENS - 1) }
        assertEquals("contextTokens must be >= 2, got 1", refused.message)
    }
}
