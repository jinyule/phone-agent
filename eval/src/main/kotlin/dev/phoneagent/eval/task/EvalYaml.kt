package dev.phoneagent.eval.task

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A decoded eval file: [value], and where each part of it came from, for validation problems. */
internal class Decoded<T>(
    val value: T,
    private val source: String,
    private val document: YamlDocument,
) {
    /** The problem [problem] at the JSON [path] of the file (`$.success[1].setting`). */
    fun problemAt(
        path: String,
        problem: String,
    ): EvalFileException = EvalFileException(source, document.markOf(path), path, problem)
}

/**
 * Decodes eval files: [YamlTree], then kotlinx serialization with the default strict settings
 * (unknown keys, unquoted strings and nulls for non-null fields fail). Every failure is an
 * [EvalFileException]: at the line of the offending node, or of the whole file where [YamlTree] says so.
 */
internal object EvalYaml {
    /** [text], read from [source], as [deserializer]'s type. */
    fun <T> decode(
        source: String,
        text: String,
        deserializer: DeserializationStrategy<T>,
    ): Decoded<T> {
        val document = YamlTree.parse(source, text)
        // Decoded from the JSON text, not the tree: only the streaming decoder reports the path from
        // the root (the tree decoder's path restarts at each nested object).
        val value =
            try {
                Json.decodeFromString(deserializer, document.json.toString())
            } catch (invalid: SerializationException) {
                val (path, problem) = describe(invalid)
                throw EvalFileException(source, document.markOf(path), path, problem, invalid)
            }
        return Decoded(value, source, document)
    }

    /**
     * The path and the problem of a kotlinx failure. kotlinx names the path only in the message
     * ("… at path: $.setup[0]"); the rest of the message after it (hints, the JSON input) is dropped.
     */
    private fun describe(invalid: SerializationException): Pair<String, String> {
        val message = invalid.message.orEmpty()
        val at = PATH.find(message)
        val path = at?.groupValues?.get(1)?.replace(MAP_KEY, ".$1") ?: ROOT_PATH
        val text = message.substring(0, at?.range?.first ?: message.length).lineSequence().first()
        val problem = text.replace(OFFSET, "").replace(MISSING_TYPE, "")
        val unknown = UNKNOWN_KEY.find(problem)?.groupValues?.get(1)
        return if (unknown != null) "$path.$unknown" to "unknown key '$unknown'" else path to problem
    }
}

private val PATH = Regex(""" at path:? (\$\S*)""")
private val MAP_KEY = Regex("""\['([^']*)']""")
private val OFFSET = Regex("""^Unexpected JSON token at offset \d+: """)
private val MISSING_TYPE = Regex(""" for type with serial name '[^']*', but (?:it was|they were) missing$""")
private val UNKNOWN_KEY = Regex("""^Encountered an unknown key '([^']*)'$""")
