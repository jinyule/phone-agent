package dev.phoneagent.buildlogic

import org.gradle.api.GradleException

/**
 * The block structure of a YAML [text], as much of YAML as a workflow uses: a mapping
 * (`key: value`) reads as a Map, a sequence (`- item`, also `- key: value` items) as a List, and
 * any other value as its text. A plain scalar may go on over deeper lines and loses a ` #` comment;
 * a quoted one keeps its quotes and any `#`. A block scalar (`|` or `>`, maybe with a chomping
 * `-`/`+` and an indentation digit) is its lines as they are, up to the first line that is not
 * blank and is indented no deeper than its key. A one-line flow collection (`[a, b]`, `{a: b}`)
 * stays text. Fails, naming the line, on what it does not read: anchors and aliases (`&a`, `*a`),
 * merge keys (`<<:`), tags (`!!str`), document markers (`---`, `...`), a flow collection over
 * several lines, indentation with a tab, and a line it cannot place.
 */
internal class YamlBlocks(
    text: String,
) {
    private val lines = text.lines().toMutableList()
    private var next = 0

    fun read(): Any? {
        val root = indent()?.let { node(it, -1) }
        if (indent() != null) fail("cannot place '${lines[next].trim()}'")
        return root
    }

    private fun fail(why: String): Nothing = throw GradleException("$CI_WORKFLOW:${next + 1}: $why")

    /** The indentation of the next line that is not blank or a comment, moving to it; null at the end. */
    private fun indent(): Int? {
        while (next < lines.size && lines[next].trim().let { it.isEmpty() || it.startsWith('#') }) next++
        val line = lines.getOrNull(next) ?: return null
        if (line.trim() == "---" || line.trim() == "...") fail("a document marker; one document only")
        if ('\t' in line.takeWhile { it.isWhitespace() }) fail("indented with a tab")
        return line.indentation()
    }

    /** The node that starts at the next line, indented [at], inside a node indented [parent]. */
    private fun node(
        at: Int,
        parent: Int,
    ): Any? {
        val line = supported(lines[next].trim())
        return when {
            ITEM.matches(line) -> sequence(at)
            KEY.matches(line) -> mapping(at)
            else -> scalar(lines[next++].trim(), parent)
        }
    }

    private fun mapping(at: Int): Map<String, Any?> =
        buildMap {
            while (indent() == at) {
                val key = KEY.matchEntire(lines[next].trim()) ?: break
                val name = key.groupValues[1].trim('"', '\'')
                if (name == "<<") fail("a merge key")
                val rest = supported(key.groupValues[2])
                next++
                put(name, value(at, rest))
            }
        }

    private fun sequence(at: Int): List<Any?> =
        buildList {
            while (indent() == at) {
                val item = ITEM.matchEntire(lines[next].trim()) ?: break
                val content = item.groupValues[1].takeUnless { it.startsWith('#') }.orEmpty()
                if (content.isEmpty()) {
                    next++
                    add(indent()?.takeIf { it > at }?.let { node(it, at) })
                } else {
                    // The item's content as a line of its own, indented where it starts.
                    val column = lines[next].trimEnd().length - content.length
                    lines[next] = " ".repeat(column) + content
                    add(node(column, at))
                }
            }
        }

    /** The value of a key indented [at], whose line goes on with [rest]. */
    private fun value(
        at: Int,
        rest: String,
    ): Any? {
        if (rest.startsWith('|') || rest.startsWith('>')) return block(at)
        if (rest.isNotEmpty() && !rest.startsWith('#')) return scalar(rest, at)
        val below = indent() ?: return null
        return when {
            below > at -> node(below, at)
            below == at && ITEM.matches(lines[next].trim()) -> sequence(at)
            else -> null
        }
    }

    /** [text], the start of a node, unless it is one this does not read. */
    private fun supported(text: String): String {
        when {
            text.firstOrNull() in NODE_PROPERTIES -> fail("an anchor, alias or tag '$text'")

            text.firstOrNull() in BLOCK_INDICATORS &&
                !BLOCK_HEADER.matches(
                    text,
                )
            -> fail("a block scalar header '$text'")

            text.startsWith('[') && !plain(text).endsWith(']') -> fail("a flow sequence over several lines")

            text.startsWith('{') && !plain(text).endsWith('}') -> fail("a flow mapping over several lines")
        }
        return text
    }

    /** A scalar: [first], and the lines after it indented deeper than [parent]. */
    private fun scalar(
        first: String,
        parent: Int,
    ): String {
        val quoted = first.startsWith('"') || first.startsWith('\'')
        val text = mutableListOf(first)
        while ((indent() ?: -1) > parent) text += lines[next++].trim()
        return text.joinToString("\n") { if (quoted) it else plain(it) }
    }

    /** A block scalar's lines: those after the key, indented [at], that are blank or deeper. */
    private fun block(at: Int): String =
        buildString {
            while (next < lines.size && (lines[next].isBlank() || lines[next].indentation() > at)) {
                append(lines[next++]).append('\n')
            }
        }

    /** A plain scalar's line without its comment. */
    private fun plain(line: String): String = line.replace(YAML_COMMENT, "")
}

private fun String.indentation(): Int = length - trimStart().length

/** A mapping's `key:`, maybe with a value (group 2); not a sequence item, a comment or a flow collection. */
private val KEY = Regex("""(?!-(?:\s|$))([^\s#{\[][^:]*?):(?:\s+(.*))?""")

/** A sequence item, `-` and maybe its content (group 1). */
private val ITEM = Regex("""-(?:\s+(.*))?""")

/** A block scalar's header: `|` or `>`, a chomping indicator and an indentation digit, a comment. */
private val BLOCK_HEADER = Regex("""[|>](?:[1-9][-+]?|[-+][1-9]?)?(?:\s+#.*)?""")

/** What starts an anchor (`&`), an alias (`*`) or a tag (`!`). */
private val NODE_PROPERTIES = setOf('&', '*', '!')

private val BLOCK_INDICATORS = setOf('|', '>')

/** A YAML comment in a plain scalar: ` #` to the end of the line. */
private val YAML_COMMENT = Regex("""\s+#.*|^#.*""")
