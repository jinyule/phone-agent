package dev.phoneagent.eval.task

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.exceptions.Mark
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.schema.CoreSchema
import java.math.BigInteger
import kotlin.jvm.optionals.getOrNull

/** A 1-based position in a YAML file. */
internal data class YamlMark(
    val line: Int,
    val column: Int,
) {
    override fun toString(): String = "$line:$column"
}

/**
 * A YAML document as a JSON tree, with the [YamlMark] of every node under its JSON path: `$` for
 * the root, then `.key` for a mapping entry and `[index]` for a sequence item (`$.setup[0].home`).
 */
internal class YamlDocument(
    val json: JsonElement,
    private val marks: Map<String, YamlMark>,
) {
    /**
     * Where the node at [path] starts; for a path not in the document, its nearest ancestor that is,
     * and for a path that is not under `$`, the root.
     */
    fun markOf(path: String): YamlMark? {
        var current = path
        while (current !in marks && current != ROOT_PATH) {
            val cut = current.lastIndexOfAny(SEGMENT_STARTS)
            current = if (cut > 0) current.substring(0, cut) else ROOT_PATH
        }
        return marks[current]
    }
}

/**
 * A problem in an eval file, rendered as `<source>:<line>:<column>: <path>: <problem>` with the
 * path relative to the document root (`success[1].setting.equals`). The position and the path are
 * left out when unknown; the path is also left out for the root.
 */
internal class EvalFileException(
    val source: String,
    val mark: YamlMark?,
    val path: String?,
    val problem: String,
    cause: Throwable? = null,
) : Exception(render(source, mark, path, problem), cause)

private fun render(
    source: String,
    mark: YamlMark?,
    path: String?,
    problem: String,
): String {
    val at = if (mark == null) source else "$source:$mark"
    val relative = path?.removePrefix(ROOT_PATH)?.removePrefix(".")?.takeIf { it.isNotEmpty() }
    return listOfNotNull(at, relative, problem).joinToString(": ")
}

/**
 * Parses eval files: YAML 1.2 with the core schema (`no` and `on` are strings), one document of at
 * most [MAX_CODE_POINTS] code points. Every feature the files do not need fails, so a file means
 * one thing: explicit tags, anchors and aliases, duplicate keys, keys that are not names
 * ([KEY]), integers that are not decimal, and floating-point numbers. Quoted scalars are always
 * strings; plain ones become JSON numbers, booleans and nulls by the core schema, so a plain `30000`
 * fails where a string is expected.
 */
internal object YamlTree {
    /** The size limit of one eval file. */
    const val MAX_CODE_POINTS: Int = 64 * 1024

    /** The [YamlDocument] of [text], read from [source]; fails with [EvalFileException]. */
    fun parse(
        source: String,
        text: String,
    ): YamlDocument {
        val root = compose(source, text) ?: throw EvalFileException(source, null, null, "the file has no document")
        val marks = mutableMapOf<String, YamlMark>()
        val json = Converter(source, marks).convert(root, ROOT_PATH)
        return YamlDocument(json, marks)
    }

    private fun compose(
        source: String,
        text: String,
    ): Node? =
        try {
            Compose(settings()).composeString(text).getOrNull()
        } catch (malformed: MarkedYamlEngineException) {
            // Syntax errors and a second document: the parser knows where.
            val problem = listOfNotNull(malformed.context, malformed.problem).filter(String::isNotBlank)
            val mark = malformed.problemMark.getOrNull()?.toYamlMark()
            throw EvalFileException(source, mark, null, problem.joinToString(", "), malformed)
        } catch (rejected: YamlEngineException) {
            // Rules without a position: the size limit, aliases of collections, collections as keys.
            throw EvalFileException(source, null, null, rejected.message.orEmpty(), rejected)
        }

    // A fresh builder each time: LoadSettings is immutable, but the schema it holds is not documented
    // as shareable between threads. Duplicate keys are checked in Converter: Compose never checks
    // them (only the constructing API does). An alias of a collection fails here, before the
    // converter would copy it once per use; every other anchor fails in the converter.
    private fun settings(): LoadSettings =
        LoadSettings
            .builder()
            .setSchema(CoreSchema())
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(MAX_CODE_POINTS)
            .build()
}

private class Converter(
    private val source: String,
    private val marks: MutableMap<String, YamlMark>,
) {
    fun convert(
        node: Node,
        path: String,
    ): JsonElement {
        val mark = node.startMark.getOrNull()?.toYamlMark()
        if (mark != null) marks[path] = mark
        if (!node.isResolved) fail(mark, path, "explicit tags (${node.tag.value}) are not allowed")
        if (node.anchor.isPresent) fail(mark, path, "anchors and aliases are not allowed")
        return when (node) {
            is ScalarNode -> scalar(node) { problem -> fail(mark, path, problem) }

            is SequenceNode -> JsonArray(node.value.mapIndexed { index, item -> convert(item, "$path[$index]") })

            is MappingNode -> mapping(node, path)

            // Only recursive keys make other nodes, and the settings leave them off.
            else -> fail(mark, path, "unsupported node ${node.nodeType}")
        }
    }

    private fun fail(
        mark: YamlMark?,
        path: String,
        problem: String,
    ): Nothing = throw EvalFileException(source, mark, path, problem)

    private fun scalar(
        node: ScalarNode,
        fail: (String) -> Nothing,
    ): JsonElement {
        val value = node.value
        if (node.scalarStyle != ScalarStyle.PLAIN) return JsonPrimitive(value)
        return when (node.tag) {
            Tag.STR -> {
                JsonPrimitive(value)
            }

            Tag.NULL -> {
                JsonNull
            }

            Tag.BOOL -> {
                JsonPrimitive(value.equals("true", ignoreCase = true))
            }

            Tag.INT -> {
                if (DECIMAL.matches(value)) {
                    JsonPrimitive(BigInteger(value))
                } else {
                    fail("integers must be decimal: $value")
                }
            }

            else -> {
                fail("${node.tag.value.substringAfterLast(':')} values are not used in eval files: $value")
            }
        }
    }

    private fun mapping(
        node: MappingNode,
        path: String,
    ): JsonObject {
        val entries = LinkedHashMap<String, JsonElement>()
        for (tuple in node.value) {
            val keyNode = tuple.keyNode
            val keyMark = keyNode.startMark.getOrNull()?.toYamlMark()
            val key =
                (keyNode as? ScalarNode)?.value?.takeIf {
                    keyNode.isResolved && keyNode.anchor.isEmpty && keyNode.scalarStyle == ScalarStyle.PLAIN
                } ?: fail(keyMark, path, "keys must be plain names")
            if (!KEY.matches(key)) fail(keyMark, path, "key '$key' is not a name ($KEY)")
            val child = "$path.$key"
            if (key in entries) fail(keyMark, child, "duplicate key '$key'")
            entries[key] = convert(tuple.valueNode, child)
        }
        return JsonObject(entries)
    }
}

private fun Mark.toYamlMark(): YamlMark = YamlMark(line + 1, column + 1)

/** The JSON path of the document root. */
internal const val ROOT_PATH: String = "$"
private val SEGMENT_STARTS = charArrayOf('.', '[')
private val DECIMAL = Regex("[-+]?[0-9]+")
private val KEY = Regex("[A-Za-z][A-Za-z0-9]*")
