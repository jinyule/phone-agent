package dev.phoneagent.core.session

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Usage
import kotlinx.serialization.json.JsonObject

/** Which conversation a request of [tokenStats] served. */
public enum class RequestKind {
    /** The main conversation: `assistant/message` and `assistant/attempt`. */
    MAIN,

    /** A side request (`side/request`, `side/response`): vision, light judgments, summaries. */
    SIDE,
}

/**
 * A row of [tokenStats]: the requests of [kind] that [model] of [provider] served, and the rounds
 * it declined in a server-side fallback (a model that only declined has a row with no requests).
 * The model asked for is named as the request named it; a model reached through a fallback, as
 * the server named it.
 */
public data class TokenStatsKey(
    val kind: RequestKind,
    val provider: ProviderId,
    val model: ModelId,
)

/**
 * What the requests of one [TokenStatsKey] that the log records cost. Every request the log records
 * is exactly one of [reported], [unreported], [interrupted] or [failed]; only [reported] ones carry
 * token counts, so an average per request divides by [reported], never by [requests]: requests that
 * reported nothing are not zero-token requests. Only [tokenStats] builds one (the constructor and
 * `copy` are internal), so no count is negative and [cacheReadTokens] never exceeds [inputTokens].
 *
 * The counts and sums are lower bounds: what the log does not record is not in them.
 * - A request steered or stopped before its first text arrived, or whose turn a bug (a failure
 *   that is no model error, such as an interceptor's) ended by then: the loop writes no record for it.
 * - The usage of a reply that broke the reply contract: the loop records it as a failed attempt
 *   (`BadResponse`) without its usage, so it counts in [failed] and adds no tokens.
 * - Tokens a failed attempt was billed for: an attempt records no usage.
 * - The compaction rounds of a `usage_iterations` that the adapter left out whole because masking
 *   would change it: that reads as no rounds, so it is not [unreadableMetadata] either.
 * - Rounds declined in a server-side fallback that no `usage_iterations` lists: those of a failed
 *   or interrupted request, and those of a reply that records the fallback without the field (or
 *   with it left out as above), which counts only the round that produced it, under
 *   `served_model`. Declined rounds are billed.
 * - The declined rounds of a reply whose last `message` or `fallback_message` round is not a
 *   `fallback_message` of its `served_model` (or that has no readable `served_model`): which rounds
 *   were declined is not guessed, so only the round that produced the reply counts.
 * - A request in flight when the process died: nothing more is written for it, and the log goes on
 *   with `session/resumed`. A main request has no record of its own until its reply or attempt, so
 *   it is not counted; a `side/request` still without a response at a later `session/resumed` is
 *   not counted either, the same way.
 *
 * @property reported complete replies that reported usage; the token sums below add up theirs.
 * @property unreported complete replies whose provider reported no usage.
 * @property interrupted requests cut by a steer, a stop or a bug that ended the turn after their
 *   first text and before a complete reply; side requests cancelled before their response (still
 *   without one at the end of the log, with no `session/resumed` after them).
 * @property failed attempts that ended in a model error (a reply that broke the reply contract
 *   included), with or without a generated text prefix.
 * @property inputTokens input of the [reported] replies, cache reads and writes included (`Usage.inputTokens`).
 * @property outputTokens output of the [reported] replies, reasoning included.
 * @property cacheReadTokens the part of [inputTokens] read from the cache.
 * @property cacheWriteTokens the part of [inputTokens] written to the cache.
 * @property reasoningTokens the part of [outputTokens] spent on reasoning, as far as replies report
 *   it (a reply that reports none adds nothing).
 * @property compactionInputTokens input of the Anthropic server-side compaction rounds of complete
 *   replies (`usage.iterations` entries of type `compaction`, kept as `providerMetadata.usage_iterations`),
 *   counted like [inputTokens] (uncached plus cache reads and writes). The top-level usage leaves
 *   these rounds out, so they are not part of [inputTokens].
 * @property compactionOutputTokens output of those compaction rounds; not part of [outputTokens].
 * @property unreadableMetadata complete replies whose `usage_iterations` or `input_transformations`
 *   is there but not in the documented shape (an array of objects, each with a string `type`;
 *   compaction and declined rounds with whole token counts in 0..[Int.MAX_VALUE]), whose `fallbacks`
 *   is there but not an array of `fallback` blocks (JSON null and `[]` hold no blocks and are
 *   readable), or that record a fallback with a `served_model` that is not a model name. Nothing of
 *   such a field is counted, so a compaction or declined round may be missing from the sums; the
 *   reply counts as usual (under the requested model when `served_model` is the unreadable field,
 *   or when `fallbacks` is and no `fallback_message` round records the fallback).
 * @property thinkingDropped complete replies whose `input_transformations` holds a
 *   `thinking_dropped` entry: the server left a stale thinking block out of the request.
 * @property declinedRounds rounds this model declined in a server-side fallback of complete
 *   replies, kept under its own key whatever model served the reply: in the `usage_iterations` of a
 *   reply that records a fallback, every `message` and `fallback_message` entry before the last of
 *   them, which is the round that produced the reply and must be a `fallback_message` of
 *   `served_model`. The first of them is the requested model's (counted under the model the request
 *   named, whatever name the round gives it) when it is a `message` round and the first `fallback`
 *   block does not name another model in `from.model`, which echoes the model the request named
 *   when that one declined (another name there is a model sticky routing went straight to); every
 *   other round is its `model`'s. Rounds, not requests: not part of [requests].
 *   Counted apart from the top-level usage the same way as the compaction rounds. Any other
 *   declined round without a readable `model` makes the whole field unreadable
 *   ([unreadableMetadata]). The documentation lists every declined hop as a `message` entry with
 *   its own `model` and the last as a `fallback_message`; a declined `fallback_message` is not
 *   documented and counts under its own `model`.
 * @property declinedInputTokens input of those rounds, counted like [inputTokens]. The top-level
 *   usage describes only the round that produced the reply, so they are not part of [inputTokens].
 * @property declinedOutputTokens output of those rounds; not part of [outputTokens].
 */
@ConsistentCopyVisibility
public data class TokenTally internal constructor(
    val reported: Int = 0,
    val unreported: Int = 0,
    val interrupted: Int = 0,
    val failed: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val compactionInputTokens: Long = 0,
    val compactionOutputTokens: Long = 0,
    val unreadableMetadata: Int = 0,
    val thinkingDropped: Int = 0,
    val declinedRounds: Int = 0,
    val declinedInputTokens: Long = 0,
    val declinedOutputTokens: Long = 0,
) {
    /** Requests sent: [reported] + [unreported] + [interrupted] + [failed]. */
    val requests: Int get() = reported + unreported + interrupted + failed

    /**
     * [cacheReadTokens] / [inputTokens] of the [reported] replies, in 0..1; `null` when
     * [inputTokens] is 0 (no reply reported input), never a division by zero.
     */
    val cacheHitRate: Double? get() = if (inputTokens == 0L) null else cacheReadTokens.toDouble() / inputTokens
}

/**
 * Token and cache statistics of a session log, per [TokenStatsKey] in the order each key first
 * appears (phase1 §3.9 rule 5: a pure fold over the records; model-layer §3.3 for the cache). Only
 * requests the log records are counted, so the statistics are lower bounds ([TokenTally] says what
 * they leave out).
 *
 * - Main requests: a complete `assistant/message` is [TokenTally.reported] or
 *   [TokenTally.unreported] by its usage. An interrupted one waits for the next main-request record
 *   (`assistant/attempt` or `assistant/message`; other records in between do not decide): when that
 *   is the `assistant/attempt` of the same attempt (the loop writes the prefix a failed attempt
 *   showed before the attempt), the two are one [TokenTally.failed] request; any other one, the next
 *   `step/start` first (attempt numbers start over in each step, so an attempt of the same number
 *   after it is another request), or the end of [records], makes it [TokenTally.interrupted].
 *   A reply is keyed by its own provider and model (the model the request named), except that a
 *   complete one recording a server-side fallback (`fallback` blocks in `fallbacks`, or a
 *   `fallback_message` round) is keyed by the model that served it (`served_model`, as the server
 *   names it); the rounds the fallback declined count apart ([TokenTally.declinedRounds]). Without a
 *   fallback `served_model` is not used: it is the server's name of the model asked for, which for
 *   an alias is a dated name, and one model would make two rows. An `assistant/attempt` is keyed by
 *   the latest `request/header` before it; an attempt with no header before it is not counted (the
 *   loop always writes one first).
 * - Side requests: each `side/request` is one request, keyed by its provider and model. A
 *   completed `side/response` counts by its usage like a reply, a server-side fallback included; a
 *   failed one is [TokenTally.failed]; one with no response is [TokenTally.interrupted], unless it
 *   was still open at a `session/resumed`: it died with the process and is not counted, like a
 *   main request in flight then. A `side/response` whose request is not in [records] is not
 *   counted.
 * - `providerMetadata` is provider data read at the boundary: whatever its shape, a reply is
 *   counted and the fold does not throw ([TokenTally.unreadableMetadata]).
 */
public fun tokenStats(records: List<SessionRecord>): Map<TokenStatsKey, TokenTally> {
    val fold = TokenFold()
    records.forEach(fold::accept)
    return fold.result()
}

/**
 * The main requests [records] confirm, counted as [tokenStats] counts them: the
 * [TokenTally.requests] of its [RequestKind.MAIN] rows. A reply cut short and the failed attempt the
 * loop wrote after it are one request; a request the log has no record of is not counted.
 */
internal fun mainRequests(records: List<SessionRecord>): Int =
    tokenStats(records).entries.sumOf { (key, tally) -> if (key.kind == RequestKind.MAIN) tally.requests else 0 }

/** The state of [tokenStats] between records. */
private class TokenFold {
    private val tallies = LinkedHashMap<TokenStatsKey, TokenTally>()

    /** Side requests without a response yet, by seq. */
    private val sides = LinkedHashMap<Long, TokenStatsKey>()
    private var header: RequestHeader? = null

    /** An interrupted `assistant/message` not counted yet: the next main-request record or `step/start` decides. */
    private var cut: AssistantMessage? = null

    /** Takes in [record]. */
    fun accept(record: SessionRecord) {
        when (val event = record.event) {
            is RequestHeader -> {
                header = event
            }

            is AssistantMessage -> {
                settle(null)
                reply(event)
            }

            is AssistantAttempt -> {
                settle(event)
                header?.let { add(main(it.provider, it.model), TokenTally::failedOnce) }
            }

            is SideRequest -> {
                sides[record.seq] = TokenStatsKey(RequestKind.SIDE, event.provider, event.model)
            }

            is SideResponse -> {
                sideResponse(record.sources, event.outcome)
            }

            // The side requests still open died with the process: not counted, like main ones.
            is SessionResumed -> {
                sides.clear()
            }

            // Attempt numbers start over in each step: a prefix still waiting was interrupted.
            is StepStarted -> {
                settle(null)
            }

            // Other records count nothing and decide no cut prefix.
            else -> {}
        }
    }

    /** The tallies; a cut prefix still waiting and side requests still without a response count as interrupted. */
    fun result(): Map<TokenStatsKey, TokenTally> {
        settle(null)
        for (key in sides.values) add(key, TokenTally::interruptedOnce)
        return tallies.toMap()
    }

    private fun reply(message: AssistantMessage) {
        if (message.interrupted) {
            cut = message
        } else {
            complete(main(message.provider, message.model), message.usage, message.providerMetadata)
        }
    }

    /**
     * Counts the cut prefix waiting, if any, now that the next main-request record or step came:
     * nothing when it is [attempt] of the same number (that failed attempt counts the request), else
     * interrupted; [attempt] is `null` for an `assistant/message`, a `step/start` or the end of the log.
     */
    private fun settle(attempt: AssistantAttempt?) {
        val prefix = cut ?: return
        cut = null
        if (attempt?.attempt != prefix.attempt) add(main(prefix.provider, prefix.model), TokenTally::interruptedOnce)
    }

    /** A side response; its only source is the `side/request` it answers (SessionInvariants). */
    private fun sideResponse(
        sources: List<Long>,
        outcome: SideOutcome,
    ) {
        val key = sources.singleOrNull()?.let(sides::remove) ?: return
        when (outcome) {
            is SideOutcome.Completed -> complete(key, outcome.response.usage, outcome.response.providerMetadata)
            is SideOutcome.Failed -> add(key, TokenTally::failedOnce)
        }
    }

    /**
     * A complete reply asked of [key]'s model: counted for the model that served it, its declined
     * rounds for theirs.
     */
    private fun complete(
        key: TokenStatsKey,
        usage: Usage?,
        metadata: JsonObject?,
    ) {
        val facts = replyFacts(metadata, key.model)
        add(facts.served?.let { key.copy(model = it) } ?: key) { it.reply(usage, facts) }
        for (round in facts.declined) {
            add(
                round.model?.let { key.copy(model = it) } ?: key,
            ) { it.declined(round.tokens) }
        }
    }

    private fun main(
        provider: ProviderId,
        model: ModelId,
    ) = TokenStatsKey(RequestKind.MAIN, provider, model)

    private fun add(
        key: TokenStatsKey,
        change: (TokenTally) -> TokenTally,
    ) {
        tallies[key] = change(tallies[key] ?: TokenTally())
    }
}

private fun TokenTally.interruptedOnce(): TokenTally = copy(interrupted = interrupted + 1)

private fun TokenTally.failedOnce(): TokenTally = copy(failed = failed + 1)

/** This tally with one more complete reply that reported [usage] (or none) and [facts]. */
private fun TokenTally.reply(
    usage: Usage?,
    facts: ReplyFacts,
): TokenTally {
    val counted =
        if (usage == null) {
            copy(unreported = unreported + 1)
        } else {
            copy(
                reported = reported + 1,
                inputTokens = inputTokens + usage.inputTokens,
                outputTokens = outputTokens + usage.outputTokens,
                cacheReadTokens = cacheReadTokens + usage.cacheReadTokens,
                cacheWriteTokens = cacheWriteTokens + usage.cacheWriteTokens,
                reasoningTokens = reasoningTokens + (usage.reasoningTokens ?: 0),
            )
        }
    return counted.copy(
        compactionInputTokens = counted.compactionInputTokens + facts.compaction.input,
        compactionOutputTokens = counted.compactionOutputTokens + facts.compaction.output,
        unreadableMetadata = counted.unreadableMetadata + if (facts.readable) 0 else 1,
        thinkingDropped = counted.thinkingDropped + if (facts.thinkingDropped) 1 else 0,
    )
}

/** This tally with one more round declined in a server-side fallback, of [tokens]. */
private fun TokenTally.declined(tokens: RoundTokens): TokenTally =
    copy(
        declinedRounds = declinedRounds + 1,
        declinedInputTokens = declinedInputTokens + tokens.input,
        declinedOutputTokens = declinedOutputTokens + tokens.output,
    )
