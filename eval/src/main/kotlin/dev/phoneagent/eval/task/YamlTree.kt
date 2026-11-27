package dev.phoneagent.eval.task

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.events.AliasEvent
import org.snakeyaml.engine.v2.events.CollectionEndEvent
import org.snakeyaml.engine.v2.events.CollectionStartEvent
import org.snakeyaml.engine.v2.events.Event
import org.snakeyaml.engine.v2.events.MappingStartEvent
import org.snakeyaml.engine.v2.events.NodeEvent
import org.snakeyaml.engine.v2.events.ScalarEvent
import org.snakeyaml.engine.v2.exceptions.Mark
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.scanner.ScannerImpl
import org.snakeyaml.engine.v2.scanner.StreamReader
import org.snakeyaml.engine.v2.schema.CoreSchema
import org.snakeyaml.engine.v2.tokens.DirectiveToken
import org.snakeyaml.engine.v2.tokens.StreamStartToken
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
 * most [MAX_CODE_POINTS] code points, collections nested at most [MAX_DEPTH] deep, at most
 * [MAX_NODES] nodes. Every feature the files do not need fails, so a file means one thing:
 * directives (`%YAML`, `%TAG` and the reserved ones, such as `%FOO`), explicit tags (`!`, `!!str`,
 * `!local`), anchors and aliases, merge keys (`<<`), duplicate keys, keys that are not names
 * ([KEY]) or are longer than [MAX_KEY_LENGTH] characters, integers that are not decimal, have
 * leading zeros or have more digits than a [Long] (19; they fail before they are converted),
 * floating-point numbers, and control characters, format characters (such as U+200B, which is not
 * seen; a byte order mark, U+FEFF, may only start the file) and unpaired surrogates in the text or in
 * a decoded scalar, and U+FFFE and U+FFFF in the text. Quoted scalars are always strings; plain ones
 * become JSON numbers, booleans and nulls by the core schema, so a plain `30000` fails where a string
 * is expected.
 *
 * Failures carry the line and column of the node or character at fault. Two fail for the whole file
 * (`<file>: <problem>`): the size limit, and a file with no document. The text's characters are checked
 * before the parser reads it, so a character the text may not hold fails first, even after a syntax
 * error; the text holds none that snakeyaml's reader refuses, which it would fail with no position. The
 * structure rules run on the parser's event stream before the document is composed: the stream is read
 * iteratively, so a deeply nested file fails at [MAX_DEPTH] instead of overflowing the composer's
 * recursion.
 */
internal object YamlTree {
    /** The size limit of one eval file, counted over the whole text, comments included. */
    const val MAX_CODE_POINTS: Int = 64 * 1024

    /**
     * The most bytes [MAX_CODE_POINTS] code points take in UTF-8, 4 each: a file with more bytes has
     * more code points, even with malformed bytes, each of which decodes to at least one.
     */
    const val MAX_FILE_BYTES: Int = 4 * MAX_CODE_POINTS

    /** How deep collections may nest; the root collection is level 1. */
    const val MAX_DEPTH: Int = 32

    /** How many nodes (scalars and collections, keys included) one file may hold. */
    const val MAX_NODES: Int = 4096

    /**
     * How long a key may be, in code points. Every node's path holds the keys above it, all names ([KEY],
     * ASCII: a UTF-16 unit each), so this bounds what the paths hold: at most [MAX_NODES] paths of at
     * most [MAX_DEPTH] keys of this many units.
     */
    const val MAX_KEY_LENGTH: Int = 64

    /** The [YamlDocument] of [text], read from [source]; fails with [EvalFileException]. */
    fun parse(
        source: String,
        text: String,
    ): YamlDocument {
        checkText(source, text)
        val root = compose(source, text) ?: throw EvalFileException(source, null, null, "the file has no document")
        val marks = mutableMapOf<String, YamlMark>()
        val json = Converter(source, marks).convert(root, ROOT_PATH)
        return YamlDocument(json, marks)
    }

    /** The failure of a file from [source] with more than [MAX_CODE_POINTS] code points. */
    fun tooLarge(source: String): EvalFileException =
        EvalFileException(source, null, null, "the file has more than $MAX_CODE_POINTS code points")

    /**
     * The rules on the raw text, before snakeyaml reads it: its size, and the characters it may hold, none
     * of which snakeyaml's reader refuses ([forbiddenAt]).
     */
    private fun checkText(
        source: String,
        text: String,
    ) {
        if (text.codePointCount(0, text.length) > MAX_CODE_POINTS) throw tooLarge(source)
        forbiddenAt(text, allowed = RAW_CONTROLS, bomAtStart = true, refused = READER_NONCHARACTERS)?.let { index ->
            throw EvalFileException(source, markAt(text, index), null, forbidden(text, index))
        }
    }

    /** The directives check, the structure rules on the event stream, then the composed document. */
    private fun compose(
        source: String,
        text: String,
    ): Node? {
        engine(source) { directives(source, text) }
        val rules = EventRules(source)
        engine(source) { Parse(settings(text)).parseString(text).forEach(rules::check) }
        return engine(source) { Compose(settings(text)).composeString(text).getOrNull() }
    }

    /** What [read], one step of snakeyaml's, gives; a failure of snakeyaml's is an [EvalFileException]. */
    private inline fun <T> engine(
        source: String,
        read: () -> T,
    ): T =
        try {
            read()
        } catch (malformed: MarkedYamlEngineException) {
            // Syntax errors and a second document: the parser knows where.
            val problem = listOfNotNull(malformed.context, malformed.problem).filter(String::isNotBlank)
            val mark = malformed.problemMark.getOrNull()?.toYamlMark()
            throw EvalFileException(source, mark, null, problem.joinToString(", "), malformed)
        } catch (rejected: YamlEngineException) {
            // The library's own limits and its reader's refusals, should EventRules or checkText ever let one
            // through: no position.
            throw EvalFileException(source, null, null, rejected.message.orEmpty(), rejected)
        }

    /**
     * Fails on a directive: snakeyaml's parser drops the ones YAML reserves (`%FOO`) without a trace,
     * so the scanner's tokens are read. Directives stand only before a document's `---`, and a file
     * holds one document, so the tokens are read up to the first that is not a directive.
     */
    private fun directives(
        source: String,
        text: String,
    ) {
        val settings = settings(text)
        val tokens = ScannerImpl(settings, StreamReader(settings, text))
        while (tokens.hasNext()) {
            val token = tokens.next()
            if (token is StreamStartToken) continue
            if (token !is DirectiveToken<*>) return
            val mark = token.startMark.getOrNull()?.toYamlMark()
            throw EvalFileException(source, mark, null, "directives (%${token.name}) are not allowed")
        }
    }

    // A fresh builder each time: LoadSettings is immutable, but the schema it holds is not documented
    // as shareable between threads. Duplicate keys are checked in Converter: Compose never checks
    // them (only the constructing API does). The library limits back up EventRules.
    // The reader reads as many chars at a time as its buffer size: at [text]'s length (the 1 more does no
    // harm) it takes the text in one read, so it copies its window once, not once for every 1024 characters
    // a token spans: a long line costs what its characters on short lines cost.
    private fun settings(text: String): LoadSettings =
        LoadSettings
            .builder()
            .setBufferSize(text.length + 1)
            .setSchema(CoreSchema())
            .setMaxAliasesForCollections(0)
            .setCodePointLimit(MAX_CODE_POINTS)
            .build()
}

/**
 * The rules of [YamlTree] that the composed tree no longer shows (compose expands merge keys, a `!`
 * tag looks resolved, nesting overflows its recursion), checked on each [Event] of the stream in
 * order. It keeps the open collections to know each node's JSON path and whether it is a key.
 */
private class EventRules(
    private val source: String,
) {
    private class Open(
        val path: String,
        val mapping: Boolean,
    ) {
        var children: Int = 0
        var key: String = ""

        /** Whether the next node of this collection is a mapping key. */
        val takesKey: Boolean get() = mapping && children % 2 == 0

        /** The JSON path of the next node; a key reports at its mapping. */
        val next: String
            get() =
                when {
                    !mapping -> "$path[$children]"
                    takesKey -> path
                    else -> "$path.$key"
                }
    }

    private val open = ArrayDeque<Open>()
    private var nodes = 0

    fun check(event: Event) {
        val mark = event.startMark.getOrNull()?.toYamlMark()
        if (event is NodeEvent) node(event, mark)
        if (event is CollectionEndEvent) open.removeLast()
    }

    private fun node(
        event: NodeEvent,
        mark: YamlMark?,
    ) {
        val parent = open.lastOrNull()
        val path = parent?.next ?: ROOT_PATH
        if (parent != null && parent.takesKey) key(event, mark, parent)
        parent?.let { it.children++ }
        nodes++
        if (nodes > YamlTree.MAX_NODES) fail(mark, path, "the file has more than ${YamlTree.MAX_NODES} nodes")
        if (event is AliasEvent || event.anchor.isPresent) fail(mark, path, "anchors and aliases are not allowed")
        when (event) {
            is ScalarEvent -> scalar(event, mark, path)
            is CollectionStartEvent -> collection(event, mark, path)
        }
    }

    private fun key(
        event: NodeEvent,
        mark: YamlMark?,
        parent: Open,
    ) {
        val plain = (event as? ScalarEvent)?.takeIf { it.isPlain && it.tag.isEmpty && it.anchor.isEmpty }
        val name = plain?.value ?: fail(mark, parent.path, "keys must be plain names")
        if (name == MERGE_KEY) fail(mark, parent.path, "merge keys ($MERGE_KEY) are not allowed")
        // Before the key is part of a path: every node under it would hold a copy.
        if (name.codePointCount(0, name.length) > YamlTree.MAX_KEY_LENGTH) {
            fail(
                mark,
                parent.path,
                "key '${name.substring(0, name.offsetByCodePoints(0, SHOWN_KEY))}…' has more than " +
                    "${YamlTree.MAX_KEY_LENGTH} characters",
            )
        }
        if (!KEY.matches(name)) fail(mark, parent.path, "key '$name' is not a name ($KEY)")
        parent.key = name
    }

    private fun scalar(
        event: ScalarEvent,
        mark: YamlMark?,
        path: String,
    ) {
        event.tag.getOrNull()?.let { fail(mark, path, "explicit tags ($it) are not allowed") }
        val value = event.value
        forbiddenAt(
            value,
            allowed = SCALAR_CONTROLS,
            bomAtStart = false,
            refused = emptySet(),
        )?.let { fail(mark, path, forbidden(value, it)) }
    }

    private fun collection(
        event: CollectionStartEvent,
        mark: YamlMark?,
        path: String,
    ) {
        event.tag.getOrNull()?.let { fail(mark, path, "explicit tags ($it) are not allowed") }
        open.addLast(Open(path, mapping = event is MappingStartEvent))
        if (open.size >
            YamlTree.MAX_DEPTH
        ) {
            fail(mark, path, "collections nest deeper than ${YamlTree.MAX_DEPTH} levels")
        }
    }

    private fun fail(
        mark: YamlMark?,
        path: String?,
        problem: String,
    ): Nothing = throw EvalFileException(source, mark, path, problem)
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
                integer(value, fail)
            }

            else -> {
                fail("${node.tag.value.substringAfterLast(':')} values are not used in eval files: $value")
            }
        }
    }

    /** [value], a plain integer; one with more digits than [MAX_INTEGER_DIGITS] fails before it is converted. */
    private fun integer(
        value: String,
        fail: (String) -> Nothing,
    ): JsonElement {
        if (!DECIMAL.matches(value)) fail("integers must be decimal, without leading zeros: $value")
        val digits = value.length - if (value[0] == '-' || value[0] == '+') 1 else 0
        if (digits > MAX_INTEGER_DIGITS) fail("an integer of $digits digits; integers have at most $MAX_INTEGER_DIGITS")
        return JsonPrimitive(BigInteger(value))
    }

    private fun mapping(
        node: MappingNode,
        path: String,
    ): JsonObject {
        val entries = LinkedHashMap<String, JsonElement>()
        for (tuple in node.value) {
            val keyNode = tuple.keyNode
            val keyMark = keyNode.startMark.getOrNull()?.toYamlMark()
            // EventRules already failed every key that is not a name ([KEY]) of a plain scalar without tag or anchor.
            val key = (keyNode as? ScalarNode)?.value ?: fail(keyMark, path, "keys must be plain names")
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
private val DECIMAL = Regex("[-+]?(?:0|[1-9][0-9]*)")

/** The most digits of an integer: a field holds at most a [Long], of 19. */
private const val MAX_INTEGER_DIGITS = 19
private const val MERGE_KEY = "<<"

/** Control characters the raw text may hold: tab and the line breaks. */
private val RAW_CONTROLS = setOf('\t'.code, '\n'.code, '\r'.code)

/** Control characters a decoded scalar may hold: tab and newline (a scalar's line breaks). */
private val SCALAR_CONTROLS = setOf('\t'.code, '\n'.code)
private const val BOM = 0xFEFF

/**
 * The noncharacters snakeyaml's reader refuses, U+FFFE and U+FFFF: it reads the whole text at once and
 * fails one with no position, ahead of any other failure. An escape may decode to one; the reader does
 * not see it.
 */
private val READER_NONCHARACTERS = setOf(0xFFFE, 0xFFFF)
private const val LAST_C0 = 0x1F
private const val DEL = 0x7F
private const val LAST_C1 = 0x9F
private const val HEX = 16

/**
 * The index of the first character of [text] that eval files never hold: a control character not in
 * [allowed] (C0, DEL, C1), an unpaired surrogate, a format character (Cf, such as U+00AD, U+200B and
 * U+2060, which a reader does not see), U+FEFF among them unless [bomAtStart] lets it open the text, or
 * one of [refused].
 *
 * On the raw text it fails all that snakeyaml's reader refuses (`StreamReader.isPrintable`), and more:
 * C0 but tab, LF and CR, and C1 but U+0085, are control characters here (as are U+0085 and DEL, which the
 * reader takes); the surrogates it refuses are unpaired ones; U+FFFE and U+FFFF are [refused].
 */
private fun forbiddenAt(
    text: String,
    allowed: Set<Int>,
    bomAtStart: Boolean,
    refused: Set<Int>,
): Int? {
    var index = 0
    while (index < text.length) {
        val char = text[index]
        val code = char.code
        val control = (code <= LAST_C0 || code in DEL..LAST_C1) && code !in allowed
        val paired = char.isHighSurrogate() && text.getOrNull(index + 1)?.isLowSurrogate() == true
        val unpaired = char.isSurrogate() && !paired
        val byteOrderMark = code == BOM && bomAtStart && index == 0
        val format = Character.getType(text.codePointAt(index)) == Character.FORMAT.toInt() && !byteOrderMark
        val fails = control || unpaired || format || code in refused
        if (fails) return index
        index += if (paired) 2 else 1
    }
    return null
}

/** What fails at [index] of [text], found by [forbiddenAt]: the character, a pair's code point. */
private fun forbidden(
    text: String,
    index: Int,
): String {
    val codePoint = text.codePointAt(index)
    val unpaired = text[index].isSurrogate() && !Character.isSupplementaryCodePoint(codePoint)
    val what = if (unpaired) "unpaired surrogate" else "character"
    val code =
        codePoint
            .toString(HEX)
            .uppercase()
            .padStart(4, '0')
    return "$what U+$code is not allowed"
}

/**
 * The [YamlMark] of the character at [index] of [text], placed as snakeyaml places its marks: CR,
 * LF and CRLF each end a line, columns are counted in code points, and a byte order mark that opens
 * the text takes no column.
 */
private fun markAt(
    text: String,
    index: Int,
): YamlMark {
    var line = 1
    var lineStart = 0
    for (at in 0 until index) {
        val char = text[at]
        // The CR of a CRLF is not a break of its own; `at + 1` is at most [index], inside the text.
        val breaks = char == '\n' || (char == '\r' && text[at + 1] != '\n')
        if (breaks) {
            line++
            lineStart = at + 1
        }
    }
    val counted = if (lineStart == 0 && index > 0 && text[0].code == BOM) 1 else lineStart
    return YamlMark(line, text.codePointCount(counted, index) + 1)
}

private val KEY = Regex("[A-Za-z][A-Za-z0-9]*")

/** How much of a key over the limit a problem shows, in code points. */
private const val SHOWN_KEY = 16
