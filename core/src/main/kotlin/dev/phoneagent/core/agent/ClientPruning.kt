package dev.phoneagent.core.agent

/**
 * These interceptors with client-side pruning of old tool results (phase1 §3.8 "客户端裁剪"), the
 * only way to add it: [PressurePrune] at [PressurePrune.WINDOW_PERCENT] % of the main model's
 * window after the `preStep` interceptors already there, and [OverflowPrune] after the
 * `requestError` ones already there (by default [RetryInterceptor] and [ReasoningDropRecovery],
 * which pass a context overflow on), both with the same [config], so they trim to the same view.
 *
 * @param contextTokens the main model's context window, in tokens, at least [MIN_CONTEXT_TOKENS].
 * @param config what pruning keeps.
 */
public fun Interceptors.withClientPruning(
    contextTokens: Int,
    config: PruneConfig = PruneConfig(),
): Interceptors {
    require(contextTokens >= MIN_CONTEXT_TOKENS) {
        "contextTokens must be >= $MIN_CONTEXT_TOKENS, got $contextTokens"
    }
    return copy(
        preStep = preStep + PressurePrune.forWindow(contextTokens, config),
        requestError = requestError + OverflowPrune(config),
    )
}
