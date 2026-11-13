package dev.phoneagent.core.session

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Usage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Which conversation a request of [tokenStats] served. */
public enum class RequestKind {
    /** The main conversation: `assistant/message` and `assistant/attempt`. */
    MAIN,

    /** A side request (`side/request`, `side/response`): vision, light judgments, summaries. */
    SIDE,
}

/** A row of [tokenStats]: the requests of [kind] that [model] of [provider] served. */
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
 * - A request steered or stopped before its first text arrived: the loop writes no record for it.
 * - The usage of a reply that broke the reply contract: the loop records it as a failed attempt
 *   (`BadResponse`) without its usage, so it counts in [failed] and adds no tokens.
 * - Tokens a failed attempt was billed for: an attempt records no usage.
 * - The compaction rounds of a `usage_iterations` that the adapter left out whole because masking
 *   would change it: that reads as no rounds, so it is not [unreadableMetadata] either.
 * - A request in flight when the process died: nothing more is written for it, and the log goes on
 *   with `session/resumed`. A main request has no record of its own until its reply or attempt, so
 *   it is not counted; a `side/request` still without a response at a later `session/resumed` is
 *   not counted either, the same way.
 *
 * @property reported complete replies that reported usage; the token sums below add up theirs.
 * @property unreported complete replies whose provider reported no usage.
 * @property interrupted requests cut by a steer or a stop after their first text and before a
 *   complete reply; side requests cancelled before their response (still without one at the end
 *   of the log, with no `session/resumed` after them).
 * @property failed attempts that ended in a model error (a reply that broke the reply contract
 *   included), with or without a prefix the user saw.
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
 *   compaction rounds with whole token counts in 0..[Int.MAX_VALUE]). Nothing of such a field is
 *   counted, so a compaction round may be missing from the sums; its reply counts as usual.
 * @property thinkingDropped complete replies whose `input_transformations` holds a
 *   `thinking_dropped` entry: the server left a stale thinking block out of the request.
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
 *   (`assistant/attempt` or `assistant/message`; records in between do not decide): when that is
 *   the `assistant/attempt` of the same attempt (the loop writes the prefix a failed attempt showed
 *   before the attempt), the two are one [TokenTally.failed] request; any other one, or the end of
 *   [records], makes it [TokenTally.interrupted].
 *   A reply is keyed by its own provider and model, an `assistant/attempt` by the latest
 *   `request/header` before it; an attempt with no header before it is not counted (the loop
 *   always writes one first).
 * - Side requests: each `side/request` is one request, keyed by its provider and model: a
 *   completed `side/response` by its usage, a failed one [TokenTally.failed], none
 *   [TokenTally.interrupted]; one still open at a `session/resumed` died with the process and is
 *   not counted, like a main request in flight then.
 * - `providerMetadata` is provider data read at the boundary: whatever its shape, a reply is
 *   counted and the fold does not throw ([TokenTally.unreadableMetadata]). A `side/response` whose request is
 *   not in [records] is not counted.
 */
public fun tokenStats(records: List<SessionRecord>): Map<TokenStatsKey, TokenTally> {
    val fold = TokenFold()
    records.forEach(fold::accept)
    return fold.result()
}

/** The state of [tokenStats] between records. */
private class TokenFold {
    private val tallies = LinkedHashMap<TokenStatsKey, TokenTally>()

    /** Side requests without a response yet, by seq. */
    private val sides = LinkedHashMap<Long, TokenStatsKey>()
    private var header: RequestHeader? = null

    /** An interrupted `assistant/message` not counted yet: the next main-request record decides. */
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
            add(main(message.provider, message.model)) { it.reply(message.usage, message.providerMetadata) }
        }
    }

    /**
     * Counts the cut prefix waiting, if any, now that the next main-request record came: nothing
     * when it is [attempt] of the same number (that failed attempt counts the request), else
     * interrupted; [attempt] is `null` for an `assistant/message` or the end of the log.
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
            is SideOutcome.Completed -> add(key) { it.reply(outcome.response.usage, outcome.response.providerMetadata) }
            is SideOutcome.Failed -> add(key, TokenTally::failedOnce)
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

/** This tally with one more complete reply that reported [usage] (or none) and [metadata]. */
private fun TokenTally.reply(
    usage: Usage?,
    metadata: JsonObject?,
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
    val rounds = compactionRounds(metadata?.get(USAGE_ITERATIONS))
    val dropped = thinkingDropped(metadata?.get(INPUT_TRANSFORMATIONS))
    return counted.copy(
        compactionInputTokens = counted.compactionInputTokens + (rounds?.input ?: 0),
        compactionOutputTokens = counted.compactionOutputTokens + (rounds?.output ?: 0),
        unreadableMetadata = counted.unreadableMetadata + if (rounds == null || dropped == null) 1 else 0,
        thinkingDropped = counted.thinkingDropped + if (dropped == true) 1 else 0,
    )
}

/** Input and output of compaction rounds. */
private data class CompactionRounds(
    val input: Long,
    val output: Long,
)

/** The compaction rounds of `usage_iterations` [iterations]: none when absent, `null` when unreadable. */
private fun compactionRounds(iterations: JsonElement?): CompactionRounds? =
    entries(iterations)?.filter { it.type == COMPACTION }?.let { compactions ->
        val rounds = compactions.mapNotNull { round(it.fields) }
        rounds.takeIf { it.size == compactions.size }?.let { readable ->
            CompactionRounds(readable.sumOf(CompactionRounds::input), readable.sumOf(CompactionRounds::output))
        }
    }

/** One compaction round: input counted like `Usage.inputTokens`; `null` when a count is unreadable. */
private fun round(fields: JsonObject): CompactionRounds? {
    val counts =
        listOf(
            count(fields, "input_tokens"),
            optionalCount(fields, "cache_read_input_tokens"),
            optionalCount(fields, "cache_creation_input_tokens"),
            count(fields, "output_tokens"),
        )
    val known = counts.filterNotNull()
    return if (known.size == counts.size) CompactionRounds(known.dropLast(1).sum(), known.last()) else null
}

/** Whether `input_transformations` [transformations] holds a `thinking_dropped`; `null` when unreadable. */
private fun thinkingDropped(transformations: JsonElement?): Boolean? =
    entries(transformations)?.any { it.type == THINKING_DROPPED }

/** An entry of a metadata array: its `type` and all its fields. */
private class MetadataEntry(
    val type: String,
    val fields: JsonObject,
)

/** The entries of [element]: none when absent or JSON null, `null` when not an array of typed objects. */
private fun entries(element: JsonElement?): List<MetadataEntry>? =
    when (element) {
        null, JsonNull -> {
            emptyList()
        }

        is JsonArray -> {
            val entries = element.mapNotNull(::entry)
            entries.takeIf { it.size == element.size }
        }

        is JsonObject, is JsonPrimitive -> {
            null
        }
    }

/** [item] as a [MetadataEntry], or `null` when it is not an object with a string `type`. */
private fun entry(item: JsonElement): MetadataEntry? {
    val fields = item as? JsonObject
    val type = (fields?.get("type") as? JsonPrimitive)?.takeIf { it.isString }
    return if (fields != null && type != null) MetadataEntry(type.content, fields) else null
}

/** The whole token count [key] of [fields] in 0..[Int.MAX_VALUE], else `null`. */
private fun count(
    fields: JsonObject,
    key: String,
): Long? =
    (fields[key] as? JsonPrimitive)
        ?.takeUnless { it.isString }
        ?.longOrNull
        ?.takeIf { it in 0..Int.MAX_VALUE }

/** Like [count], but 0 when [key] is absent or JSON null. */
private fun optionalCount(
    fields: JsonObject,
    key: String,
): Long? = if (fields[key] == null || fields[key] is JsonNull) 0 else count(fields, key)

private const val USAGE_ITERATIONS = "usage_iterations"
private const val INPUT_TRANSFORMATIONS = "input_transformations"
private const val COMPACTION = "compaction"
private const val THINKING_DROPPED = "thinking_dropped"
