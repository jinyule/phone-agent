package dev.phoneagent.core.session

import dev.phoneagent.core.ids.ModelId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Input (counted like `Usage.inputTokens`) and output of server-side rounds. */
internal data class RoundTokens(
    val input: Long,
    val output: Long,
)

/** A round declined in a server-side fallback, of [model]; `null` for the model the request asked for. */
internal class DeclinedRound(
    val model: ModelId?,
    val tokens: RoundTokens,
)

/**
 * What a complete reply's `providerMetadata` adds to its tally, read at the boundary: a field out
 * of shape adds nothing and makes it not [readable].
 */
internal class ReplyFacts(
    /** The model that served a reply recording a server-side fallback, else `null`. */
    val served: ModelId?,
    /** Its compaction rounds, summed. */
    val compaction: RoundTokens,
    /** The rounds its fallback declined. */
    val declined: List<DeclinedRound>,
    val thinkingDropped: Boolean,
    val readable: Boolean,
)

/**
 * The [ReplyFacts] of [metadata]. A reply records a server-side fallback when it has `fallbacks`
 * or a `fallback_message` round; only then does `served_model` name its key, since without one it
 * is the server's name of the model asked for (a dated name for an alias), and only then are
 * rounds declined.
 */
internal fun replyFacts(metadata: JsonObject?): ReplyFacts {
    val entries = entries(metadata?.get(USAGE_ITERATIONS))
    val dropped = thinkingDropped(metadata?.get(INPUT_TRANSFORMATIONS))
    val fallbacks = metadata?.get(FALLBACKS)
    val fallback =
        (fallbacks != null && fallbacks !is JsonNull) || entries.orEmpty().any { it.type == FALLBACK_MESSAGE }
    val servedBy = metadata?.get(SERVED_MODEL).takeIf { fallback }
    val served = servedBy?.let(::modelId)
    val compaction = entries?.let(::compactionRounds)
    val declined = entries?.let { if (fallback) declinedRounds(it, served) else emptyList() }
    // An unreadable usage_iterations adds nothing, whichever of its rounds is out of shape.
    return ReplyFacts(
        served,
        compaction.takeIf { declined != null } ?: RoundTokens(0, 0),
        declined.takeIf { compaction != null }.orEmpty(),
        dropped == true,
        compaction != null && declined != null && dropped != null && (servedBy == null || served != null),
    )
}

/** The compaction rounds of the `usage_iterations` [entries], summed; `null` when one is unreadable. */
private fun compactionRounds(entries: List<MetadataEntry>): RoundTokens? {
    val rounds = entries.filter { it.type == COMPACTION }.map { round(it.fields) ?: return null }
    return RoundTokens(rounds.sumOf(RoundTokens::input), rounds.sumOf(RoundTokens::output))
}

/**
 * The rounds a fallback that [served] the reply declined, from the `usage_iterations` [entries]:
 * every `message` and `fallback_message` before the last one, which produced the reply (the
 * top-level usage is that round); `null` when one of them is unreadable. None when that last one
 * is not a `fallback_message` of [served] (or [served] is `null`): which rounds were declined is
 * then not guessed.
 */
private fun declinedRounds(
    entries: List<MetadataEntry>,
    served: ModelId?,
): List<DeclinedRound>? {
    val rounds = entries.filter { it.type == MESSAGE || it.type == FALLBACK_MESSAGE }
    val declined = rounds.dropLast(1).map { declinedRound(it) ?: return null }
    val producer =
        rounds
            .lastOrNull()
            ?.takeIf { it.type == FALLBACK_MESSAGE }
            ?.fields
            ?.get("model")
            ?.let(::modelId)
    return if (producer != null && producer == served) declined else emptyList()
}

/**
 * [entry] as a declined round: a `message` round is the requested model's (its own `model` may be
 * the server's name for it), a `fallback_message` one its `model`'s; `null` when a count or that
 * model cannot be read.
 */
private fun declinedRound(entry: MetadataEntry): DeclinedRound? {
    val tokens = round(entry.fields) ?: return null
    return if (entry.type == MESSAGE) {
        DeclinedRound(null, tokens)
    } else {
        entry.fields["model"]?.let(::modelId)?.let { DeclinedRound(it, tokens) }
    }
}

/** [element] as a model name, or `null` when it is not a string `ModelId` accepts. */
private fun modelId(element: JsonElement): ModelId? {
    val name = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return try {
        ModelId(name)
    } catch (expected: IllegalArgumentException) {
        // Blank, too long or with control characters: provider data out of shape, not a name.
        null
    }
}

/** One server-side round: input counted like `Usage.inputTokens`; `null` when a count is unreadable. */
private fun round(fields: JsonObject): RoundTokens? {
    val counts =
        listOf(
            count(fields, "input_tokens"),
            optionalCount(fields, "cache_read_input_tokens"),
            optionalCount(fields, "cache_creation_input_tokens"),
            count(fields, "output_tokens"),
        )
    val known = counts.filterNotNull()
    return if (known.size == counts.size) RoundTokens(known.dropLast(1).sum(), known.last()) else null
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
private const val MESSAGE = "message"
private const val FALLBACK_MESSAGE = "fallback_message"
private const val FALLBACKS = "fallbacks"
private const val SERVED_MODEL = "served_model"
private const val THINKING_DROPPED = "thinking_dropped"
