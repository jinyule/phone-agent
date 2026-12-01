package dev.phoneagent.core.agent

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.RequestHeader

/**
 * The `requestError` recovery from a context overflow on the client-side protocols (phase1 §3.8
 * "客户端裁剪"): on a [ModelError.ContextOverflow] it prunes old tool results to what [config]
 * keeps, whatever the threshold ([resultPrunes], written as `compaction/…` records with
 * `trigger = OVERFLOW`), and retries at once when that changed something. Give it the same
 * [config] as [PressurePrune], so both trim to the same view.
 *
 * Otherwise the error goes down the chain, whose end fails the step: when nothing is left to
 * prune (a SKIPPED compaction is written), so an overflow again right after a prune is not retried
 * a second time; and on the Anthropic path (the latest `request/header`, the failed attempt's,
 * says [ModelProtocol.ANTHROPIC_MESSAGES]), where history is only appended, prunes change nothing
 * and a retry would send the same request. Other errors go down the chain untouched. Decided from
 * the log alone. Added only by [withClientPruning], after the `requestError` interceptors already
 * there.
 *
 * @property config what pruning keeps.
 */
internal class OverflowPrune(
    val config: PruneConfig = PruneConfig(),
) : Interceptor<RequestFailure, Recovery> {
    override suspend fun intercept(
        input: RequestFailure,
        chain: Chain<RequestFailure, Recovery>,
    ): Recovery {
        if (input.error !is ModelError.ContextOverflow || appendOnly(input.log)) return chain.proceed(input)
        val pruned = input.log.pruneResults(CompactionTrigger.OVERFLOW, null, config)
        return if (pruned) Recovery.Retry(0) else chain.proceed(input)
    }

    private suspend fun appendOnly(log: StepLog): Boolean {
        val latest = log.records().asReversed().firstNotNullOfOrNull { it.event as? RequestHeader }
        return latest?.protocol == ModelProtocol.ANTHROPIC_MESSAGES
    }
}
