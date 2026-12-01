package dev.phoneagent.core.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a linear scan of JSON text finds before it is parsed: that nesting stays within a limit
 * (the parser recurses per level), and how many members each object has, in the order the objects
 * open. The parser keeps one member per key, so a parsed object with fewer members than its text
 * repeated a key: two readers of such a body may disagree on its values.
 *
 * The scan skips string contents and their escapes and uses no regular expression. On text that
 * is not JSON its counts mean nothing; the parser rejects such text.
 */
internal class JsonShape private constructor(
    private val memberCounts: List<Int>,
) {
    /** Whether every object of [parsed], the parse of the scanned text, kept all its members. */
    fun matches(parsed: JsonElement): Boolean {
        val objects = mutableListOf<JsonObject>()
        collectObjects(parsed, objects)
        return objects.map { it.size } == memberCounts
    }

    companion object {
        /** Scans [text]; `null` when objects and arrays nest deeper than [maxDepth]. */
        fun scan(
            text: String,
            maxDepth: Int,
        ): JsonShape? {
            val counts = mutableListOf<Int>()
            // Per open container: the index of its count in [counts], or -1 for an array.
            val open = ArrayDeque<Int>()
            var at = 0
            while (at < text.length) {
                val c = text[at]
                at++
                when (c) {
                    '"' -> {
                        at = afterString(text, at)
                    }

                    '{', '[' -> {
                        if (open.size == maxDepth) return null
                        open.addLast(if (c == '{') counts.size else -1)
                        if (c == '{') counts += 0
                    }

                    '}', ']' -> {
                        open.removeLastOrNull()
                    }

                    ':' -> {
                        open.lastOrNull()?.takeIf { it >= 0 }?.let { counts[it]++ }
                    }
                }
            }
            return JsonShape(counts)
        }

        /** Index after the quote closing the string whose contents start at [from], or the end of [text]. */
        private fun afterString(
            text: String,
            from: Int,
        ): Int {
            var at = from
            while (at < text.length && text[at] != '"') at += if (text[at] == '\\') 2 else 1
            return minOf(at + 1, text.length)
        }

        /** Objects of [element] in the order their text opens: each before its members. */
        private fun collectObjects(
            element: JsonElement,
            into: MutableList<JsonObject>,
        ) {
            when (element) {
                is JsonObject -> {
                    into += element
                    element.values.forEach { collectObjects(it, into) }
                }

                is JsonArray -> {
                    element.forEach { collectObjects(it, into) }
                }

                is JsonPrimitive -> {
                    return
                }
            }
        }
    }
}
