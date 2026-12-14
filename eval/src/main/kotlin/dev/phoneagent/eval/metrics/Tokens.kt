package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TokenTally
import dev.phoneagent.core.session.tokenStats

/**
 * What the requests of one kind in a run's agent log cost: the [requests]
 * the log records and the token sums of the replies that reported usage, every model added up.
 * Lower bounds, as `TokenTally` says: what the log does not record is not here. The rounds of
 * server-side compaction and of a declined fallback count apart in `TokenTally` and not here.
 *
 * @property requests requests the log records, failed and interrupted ones included.
 * @property input input tokens, cache reads and writes included.
 * @property output output tokens, reasoning included.
 * @property cacheRead the part of [input] read from the cache.
 * @property reasoning the part of [output] spent on reasoning, as far as replies report it.
 */
internal data class TokenSums(
    val requests: Int,
    val input: Long,
    val output: Long,
    val cacheRead: Long,
    val reasoning: Long,
) {
    init {
        require(requests >= 0 && input >= 0 && output >= 0) { "token counts are not negative" }
        require(
            cacheRead in 0..input && reasoning in 0..output,
        ) { "cache reads and reasoning are parts of input and output" }
    }

    /** [input] + [output]. */
    val total: Long get() = input + output

    companion object {
        /** No request. */
        val NONE: TokenSums = TokenSums(0, 0, 0, 0, 0)

        /** The sums of [tallies]. */
        fun of(tallies: Collection<TokenTally>): TokenSums =
            TokenSums(
                tallies.sumOf { it.requests },
                tallies.sumOf { it.inputTokens },
                tallies.sumOf { it.outputTokens },
                tallies.sumOf { it.cacheReadTokens },
                tallies.sumOf { it.reasoningTokens },
            )
    }
}

/**
 * The tokens of a run: the main conversation and the side requests apart.
 *
 * @property main the main conversation's requests.
 * @property side the side requests (vision, light judgments, summaries).
 */
internal data class TokenUse(
    val main: TokenSums,
    val side: TokenSums,
) {
    /** The sums of [kind]. */
    operator fun get(kind: RequestKind): TokenSums =
        when (kind) {
            RequestKind.MAIN -> main
            RequestKind.SIDE -> side
        }

    companion object {
        /** A run that sent no request, or whose log was never read. */
        val NONE: TokenUse = TokenUse(TokenSums.NONE, TokenSums.NONE)

        /** The tokens [log] records, by `tokenStats`. */
        fun of(log: List<SessionRecord>): TokenUse {
            val stats = tokenStats(log)

            fun sums(kind: RequestKind) = TokenSums.of(stats.filterKeys { it.kind == kind }.values)
            return TokenUse(sums(RequestKind.MAIN), sums(RequestKind.SIDE))
        }
    }
}

/**
 * The tokens of one request kind over a group's valid runs: the distribution of each
 * sum, and [perSuccess], what a success costs: the input and output of every valid run divided by
 * the successes (`null` without one), so the runs that failed are paid for too.
 */
internal data class TokenSpread(
    val requests: Distribution?,
    val input: Distribution?,
    val output: Distribution?,
    val cacheRead: Distribution?,
    val reasoning: Distribution?,
    val perSuccess: Double?,
) {
    companion object {
        /** The spread of [kind] over [valid] runs, [successes] of them successes. */
        fun of(
            kind: RequestKind,
            valid: List<RunResult>,
            successes: Int,
            withStd: Boolean,
        ): TokenSpread {
            val sums = valid.map { it.stats.tokens[kind] }

            fun spread(of: (TokenSums) -> Long) = Distribution.of(sums.map(of), withStd)
            return TokenSpread(
                requests = spread { it.requests.toLong() },
                input = spread(TokenSums::input),
                output = spread(TokenSums::output),
                cacheRead = spread(TokenSums::cacheRead),
                reasoning = spread(TokenSums::reasoning),
                perSuccess = if (successes == 0) null else sums.sumOf(TokenSums::total).toDouble() / successes,
            )
        }
    }
}
