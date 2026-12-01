package dev.phoneagent.core.agent

import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.CompactionEnded
import dev.phoneagent.core.session.CompactionStarted
import dev.phoneagent.core.session.CompactionTrigger
import dev.phoneagent.core.session.SessionRecord

/**
 * The `preStep` pruning of old tool results under context pressure (phase1 §7.2; "ImagePrune" in
 * the WP17 inventory): it trims old screenshots and screen texts to what [config] keeps
 * ([resultPrunes], written as `compaction/…` records with `trigger = PRESSURE`), then the step proceeds.
 *
 * It prunes once per crossing of [pruneAboveTokens], decided from the log alone: when the input
 * of the latest reply that reports usage reached it, and no compaction since the last reply below
 * it got to its end. One cut off midway (a `compaction/start` with no `compaction/end` after it) is
 * finished in the next step; the prunes it wrote stand and are not written again. Pruning breaks
 * the prompt cache of everything after the first change, so it does not run every step: a step
 * after a prune that still sends as much waits until a reply drops below the threshold and the
 * next one crosses it again (a context overflow on the way is [OverflowPrune]'s). It writes
 * whatever the protocol: `deriveMessages` leaves the prunes out on the Anthropic path (history
 * only appended there), which this step cannot know yet (phase1 §7.2).
 *
 * Added only by [withClientPruning], which gives [OverflowPrune] the same [config].
 *
 * @property pruneAboveTokens input tokens of a reply that start a prune, > 0; [forWindow] gives the
 *   phase1 §7.2 value for a window.
 * @property config what pruning keeps.
 */
internal class PressurePrune(
    val pruneAboveTokens: Int,
    val config: PruneConfig = PruneConfig(),
) : Interceptor<PreStepInput, PreStepResult> {
    init {
        require(pruneAboveTokens > 0) { "pruneAboveTokens must be > 0, got $pruneAboveTokens" }
    }

    override suspend fun intercept(
        input: PreStepInput,
        chain: Chain<PreStepInput, PreStepResult>,
    ): PreStepResult {
        due(input.log.records())?.let { input.log.pruneResults(CompactionTrigger.PRESSURE, it, config) }
        return chain.proceed(input)
    }

    /** The latest reply's input tokens when a prune is due, else `null`. */
    private fun due(records: List<SessionRecord>): Int? {
        val replies =
            records.withIndex().mapNotNull { (index, record) ->
                (record.event as? AssistantMessage)?.usage?.let { index to it.inputTokens }
            }
        val below = replies.lastOrNull { (_, tokens) -> tokens < pruneAboveTokens }?.first ?: -1
        val since = records.drop(below + 1)
        val started = since.indexOfFirst { it.event is CompactionStarted }
        val handled = started >= 0 && since.drop(started + 1).any { it.event is CompactionEnded }
        return replies.lastOrNull()?.second?.takeIf { it >= pruneAboveTokens && !handled }
    }

    /** The phase1 §7.2 threshold. */
    companion object {
        /** Pruning starts at this share of the main model's window, in percent. */
        const val WINDOW_PERCENT: Int = 60

        /** A prune at [WINDOW_PERCENT] % of a window of [contextTokens], keeping what [config] keeps. */
        fun forWindow(
            contextTokens: Int,
            config: PruneConfig = PruneConfig(),
        ): PressurePrune = PressurePrune((contextTokens.toLong() * WINDOW_PERCENT / PERCENT).toInt(), config)
    }
}

private const val PERCENT = 100

/**
 * The smallest main-model context window [withClientPruning] takes, in tokens: the first one whose
 * [PressurePrune.WINDOW_PERCENT] % is a whole token, so pruning has a threshold. Anything that lets
 * a user set the main model's window (the app's model settings) checks against this value, and
 * only this one.
 */
public const val MIN_CONTEXT_TOKENS: Int = (PERCENT + PressurePrune.WINDOW_PERCENT - 1) / PressurePrune.WINDOW_PERCENT
