package dev.phoneagent.buildlogic

import org.gradle.api.GradleException

/**
 * The block structure of a YAML [text], reading only the YAML a workflow like [CI_WORKFLOW] uses
 * and failing, naming the line, on anything else rather than reading it some other way than
 * GitHub would. A mapping reads as a Map, a sequence as a List, any other value as its text.
 *
 * What it reads:
 * - a key: letters, digits, `_`, `.` and `-`, then `:` and a blank or the end of the line; each
 *   key once in its mapping;
 * - a sequence item: `-`, then a blank and its content, or the end of the line; content that
 *   starts with a key is a mapping whose keys line up with it (`- key: value`);
 * - a value on the line of its key or item:
 *   - a plain scalar: one line, which does not start with an indicator (`&`, `*`, `!`, `%`, `@`,
 *     a backquote, a quote, a bracket, a brace, `,`, `#`, `|`, `>`, or `-`, `?`, `:` and a
 *     blank), and has no `:` before a blank or at its end; a ` #` comment is left out;
 *   - a quoted scalar: one line, `"…"` without a backslash or `'…'` (with `''` for a quote), which
 *     keeps its quotes, its `''` and any `:` or `#` inside them (the reader of the value undoes
 *     them), maybe followed by a ` #` comment, which is left out;
 *   - a flow sequence on one line whose items are plain words (letters, digits, `_`, `.`, and
 *     also `/`, `*`, `+`, `~`, `-` after the first) or quoted text without commas, brackets or
 *     braces (`[a, 'b']`), and an empty flow mapping (`{}`); either stays text, without a comment;
 *   - a literal block scalar (`|`, maybe with a chomping `-`/`+` and an indentation digit, and a
 *     comment): its lines from the next line up to the first one that is not blank and is indented
 *     no deeper than its key or item, each indented at least as deep as the first that is not
 *     blank, without that first one's indentation, as YAML gives them (an indentation digit is not
 *     looked at: a first line deeper than it gives up its extra spaces too);
 * - blank lines, comment lines, indentation with spaces, and a byte order mark at the start, which
 *   is left out.
 *
 * Anything else fails: a key with a blank before its `:`, a quoted key, an anchor, alias, tag
 * (`&a`, `*a`, `!!str`) or merge key (`<<:`) wherever it is, a plain scalar over several lines, a
 * quoted one not closed on its line or followed by more than a comment, a double-quoted one with a
 * backslash (an escape, which this would not undo), a flow collection over several lines, nested,
 * holding a mapping or anything but the items above, a folded block scalar (`>`, which YAML folds
 * into fewer lines than it is written on, so the shell would not get the lines read here), a block
 * scalar line indented less than its first (a tab inside the block's indentation is that too), a
 * document marker (`---`, `...`, also followed by a comment), a tab or any other character than a
 * space in the indentation, and a line it cannot place.
 */
internal class YamlBlocks(
    text: String,
) {
    private val lines = text.removePrefix(BYTE_ORDER_MARK).lines().toMutableList()
    private var next = 0

    fun read(): Any? {
        val root = indent()?.let { node(it, -1) }
        if (indent() != null) fail("cannot place '${lines[next].trim()}'")
        return root
    }

    /** Fails naming the line at [index] (from 0), by default the next one. */
    private fun fail(
        why: String,
        index: Int = next,
    ): Nothing = throw GradleException("$CI_WORKFLOW:${index + 1}: $why")

    /** The indentation of the next line that is not blank or a comment, moving to it; null at the end. */
    private fun indent(): Int? {
        while (next < lines.size && lines[next].trim().let { it.isEmpty() || it.startsWith('#') }) next++
        val line = lines.getOrNull(next) ?: return null
        if (DOCUMENT_MARKER.matches(line.trim())) fail("a document marker; one document only")
        val indentation = line.takeWhile { it.isWhitespace() }
        if ('\t' in indentation) fail("indented with a tab")
        if (indentation.any { it != ' ' }) fail("indented with another character than a space")
        return line.indentation()
    }

    /** The node that starts at the next line, indented [at], inside a node indented [parent]. */
    private fun node(
        at: Int,
        parent: Int,
    ): Any? {
        val line = lines[next].trim()
        return when {
            ITEM.matches(line) -> sequence(at)
            KEY.matches(line) -> mapping(at)
            else -> inline(lines[next++].trim(), parent)
        }
    }

    private fun mapping(at: Int): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        while (indent() == at) {
            val line = lines[next].trim()
            val key = KEY.matchEntire(line) ?: fail("a key this does not read '$line'")
            val name = key.groupValues[1]
            if (name in map) fail("the key '$name' a second time")
            next++
            map[name] = value(at, key.groupValues[2])
        }
        return map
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
        if (rest.isNotEmpty() && !rest.startsWith('#')) return inline(rest, at)
        val below = indent() ?: return null
        return when {
            below > at -> node(below, at)
            below == at && ITEM.matches(lines[next].trim()) -> sequence(at)
            else -> null
        }
    }

    /** The value [text] on the line of a key or an item, the line before the next, inside a node indented [parent]. */
    private fun inline(
        text: String,
        parent: Int,
    ): String {
        if (text.first() == FOLDED) fail("a folded block scalar '$text'; only literal ones ('|') are read", next - 1)
        if (text.first() == LITERAL) {
            if (!BLOCK_HEADER.matches(text)) fail("a block scalar header '$text'", next - 1)
            return block(parent)
        }
        val value = scalar(text, next - 1)
        if ((indent() ?: -1) > parent) fail("a scalar over several lines")
        return value
    }

    /** The one-line scalar [text] of the line at [index] without its comment, unless it is one this does not read. */
    private fun scalar(
        text: String,
        index: Int,
    ): String {
        val read = QUOTED.matchEntire(text) ?: FLOW.matchEntire(text)
        if (read != null) {
            val value = read.groupValues[1]
            if (value.startsWith('"') && '\\' in value) fail("a backslash in a double-quoted scalar '$text'", index)
            return value
        }
        val value = text.replace(YAML_COMMENT, "")
        when {
            text.first() in FLOW_START -> fail("a flow collection this does not read '$text'", index)
            text.first() in NODE_PROPERTIES -> fail("an anchor, alias or tag '$text'", index)
            KEY_LIKE.matches(value) -> fail("a key this does not read '$text'", index)
            !PLAIN.matches(value) -> fail("a value this does not read '$text'", index)
        }
        return value
    }

    /**
     * A block scalar's lines: those after its header that are blank or indented deeper than
     * [parent], each indented at least as deep as the first that is not blank, without that
     * first one's indentation.
     */
    private fun block(parent: Int): String {
        val read = mutableListOf<String>()
        var first = -1
        while (next < lines.size) {
            val line = lines[next]
            val spaces = line.takeWhile { it == ' ' }.length
            if (line.isNotBlank()) {
                if (spaces <= parent) break
                if (first < 0) first = spaces
                if (spaces < first) fail("a block scalar line indented less than its first")
            }
            read += line
            next++
        }
        return read.joinToString("") { it.drop(maxOf(first, 0)) + "\n" }
    }
}

private fun String.indentation(): Int = length - trimStart().length

/** A mapping's key (group 1) and maybe its value (group 2). */
private val KEY = Regex("""([A-Za-z0-9_.-]+):(?:\s+(.*))?""")

/** A sequence item, `-` and maybe its content (group 1). */
private val ITEM = Regex("""-(?: +(.*))?""")

/** A scalar that YAML reads as a key: a `:` before a blank or at the end. */
private val KEY_LIKE = Regex(""".*?:(?:\s.*)?""")

/** A plain scalar on one line, its comment left out. */
private val PLAIN = Regex("""(?![-?:](?:\s|$))[^\s&*!%@`'"\[\]{},#|>](?:(?!:(?:\s|$)).)*""")

/** A quoted scalar (group 1), maybe with a comment. */
private val QUOTED = Regex("""("(?:[^"\\]|\\.)*"|'(?:[^']|'')*')(?:\s+#.*)?""")

private const val FLOW_ITEM = """(?:"[^"\\,\[\]{}]*"|'[^',\[\]{}]*'|[A-Za-z0-9_.][A-Za-z0-9_./*+~-]*)"""

/** A one-line flow sequence of [FLOW_ITEM]s or an empty flow mapping (group 1), maybe with a comment. */
private val FLOW = Regex("""(\[\s*(?:$FLOW_ITEM(?:\s*,\s*$FLOW_ITEM)*)?\s*]|\{\s*})(?:\s+#.*)?""")

private val FLOW_START = setOf('[', '{')

/** A literal block scalar's header: `|`, a chomping indicator and an indentation digit, a comment. */
private val BLOCK_HEADER = Regex("""\|(?:[1-9][-+]?|[-+][1-9]?)?(?:\s+#.*)?""")

/** A document marker, maybe followed by more on its line. */
private val DOCUMENT_MARKER = Regex("""(?:---|\.\.\.)(?:\s.*)?""")

/** What starts an anchor (`&`), an alias (`*`) or a tag (`!`). */
private val NODE_PROPERTIES = setOf('&', '*', '!')

/** U+FEFF, which an editor may write at the start of a file. */
private val BYTE_ORDER_MARK = Char(0xFEFF).toString()

/** What starts a literal block scalar, which this reads. */
private const val LITERAL = '|'

/** What starts a folded block scalar, which this does not read. */
private const val FOLDED = '>'

/** A YAML comment in a plain scalar: ` #` to the end of the line. */
private val YAML_COMMENT = Regex("""\s+#.*|^#.*""")
