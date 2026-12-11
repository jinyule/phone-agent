package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.io.File

/** The YAML [YamlBlocks] reads, and what it refuses. */
class YamlBlocksTest {
    /** What [text] reads as, or the message it fails with: a failure is a value the assertions compare. */
    private fun read(text: String): Any? = runCatching { YamlBlocks(text).read() }.getOrElse { "failed: ${it.message}" }

    @Test
    fun aMappingIsAMapOfItsKeys() {
        assertEquals(
            mapOf("a" to "1", "b" to mapOf("c" to "2", "d" to null), "e" to null, "f_1.x-y" to "3"),
            read("a: 1\nb:\n  c: 2\n  d:\ne:\nf_1.x-y: 3\n"),
        )
    }

    @Test
    fun aSequenceIsAListOfItsItems() {
        assertEquals(mapOf("a" to listOf("x", "y"), "b" to "z"), read("a:\n  - x\n  - y\nb: z\n"))
        assertEquals(mapOf("a" to listOf("x", "y"), "b" to "z"), read("a:\n- x\n- y\nb: z\n"))
        assertEquals(mapOf("a" to listOf(mapOf("c" to "1"))), read("a:\n  -\n    c: 1\n"))
    }

    @Test
    fun anItemThatStartsWithAKeyIsAMappingAtThatKeysColumn() {
        assertEquals(
            mapOf("s" to listOf(mapOf("k" to "1", "l" to mapOf("m" to "2")), mapOf("n" to "3"))),
            read("s:\n  - k: 1\n    l:\n      m: 2\n  -   n: 3\n"),
        )
    }

    @Test
    fun aPlainScalarIsOneLineThatDoesNotStartWithAnIndicator() {
        assertEquals(
            mapOf("a" to "x:y", "b" to ":a:b", "c" to "-1 a, b (c) {d} [e] \${{ f }}", "d" to "https://x#y"),
            read("a: x:y\nb: :a:b\nc: -1 a, b (c) {d} [e] \${{ f }}\nd: https://x#y\n"),
        )
    }

    @Test
    fun aBlockScalarIsItsLinesUpToTheFirstNotDeeperThanItsKey() {
        assertEquals(mapOf("a" to "x\n\n y\n", "b" to "z"), read("a: |\n  x\n\n   y\nb: z\n"))
        assertEquals(mapOf("a" to "\n\nx\n  \n", "b" to "z"), read("a: |\n\n \n  x\n    \nb: z\n"))
        // No line that is not blank: the blank ones are kept as they are.
        assertEquals(mapOf("a" to "\n \n", "b" to "z"), read("a: |\n\n \nb: z\n"))
        assertEquals(
            mapOf("s" to listOf(mapOf("run" to "x: 1\n# y\n", "if" to "z"))),
            read("s:\n  - run: |\n      x: 1\n      # y\n    if: z\n"),
        )
        assertEquals(
            mapOf("a" to listOf("x # y\n", "one\n\n two\n", "z")),
            read("a:\n  - |\n    x # y\n  - |-\n    one\n\n     two\n  - z\n"),
        )
        assertEquals(mapOf("a" to "x\n\ty\n", "b" to "z"), read("a: |\n  x\n  \ty\nb: z\n"))
        for (header in listOf("|-", "|+", "|2", "|1-", "|+9", "| # a comment")) {
            assertEquals(mapOf("a" to "x\n", "b" to "z"), read("a: $header\n   x\nb: z\n"), header)
        }
    }

    @Test
    fun commentsAreLeftOutButAHashInQuotesIsKept() {
        assertEquals(
            mapOf("a" to "x", "b" to mapOf("c" to "y#z")),
            read("# head\na: x # trailing\n   # indented\nb: # after a key\n  c: y#z\n# tail\n"),
        )
        assertEquals(mapOf("a" to "\"x #y\"", "b" to "'x #y'"), read("a: \"x #y\"\nb: 'x #y'\n"))
        assertEquals(
            mapOf("a" to "\"x\"", "b" to "'it''s'", "c" to "'k: v$BS'", "d" to listOf("\"k: v\"", "'#'")),
            read("a: \"x\" # y\nb: 'it''s' # y\nc: 'k: v$BS' # \"\nd:\n  - \"k: v\" # y\n  - '#'\n"),
        )
        assertEquals(mapOf("a" to listOf("x", null)), read("a:\n  - x # trailing\n  - # an empty item\n"))
    }

    @Test
    fun aOneLineFlowSequenceOfWordsOrAnEmptyFlowMappingStaysText() {
        assertEquals(
            mapOf("a" to "[x, y-1.z]", "b" to "{}", "c" to "[]", "d" to "[ \"a: #b\" , 'c/**' ]"),
            read("a: [x, y-1.z] # z\nb: {} # z\nc: []\nd: [ \"a: #b\" , 'c/**' ] # z\n"),
        )
    }

    @Test
    fun whatItDoesNotReadFailsNamingTheLine() {
        val refused =
            mapOf(
                "a: &x 1\nb: 2\n" to "1: an anchor, alias or tag '&x 1'",
                "a: 1\nb: *x\n" to "2: an anchor, alias or tag '*x'",
                "a:\n  - &x\n    b: 1\n" to "2: an anchor, alias or tag '&x'",
                "a: !!str 1\n" to "1: an anchor, alias or tag '!!str 1'",
                "a: 1\n---\nb: 2\n" to "2: a document marker; one document only",
                "---\na: 1\n" to "1: a document marker; one document only",
                "a: 1\n...\n" to "2: a document marker; one document only",
                "--- # doc\na: 1\n" to "1: a document marker; one document only",
                "a: 1\n... # end\n" to "2: a document marker; one document only",
                "a:\n\tb: 1\n" to "2: indented with a tab",
                "a:\n  \tb: 1\n" to "2: indented with a tab",
                "a:\n$NBSP b: 1\n" to "2: indented with another character than a space",
                "a:\n  ${NBSP}b: 1\n" to "2: indented with another character than a space",
                "a:\n${IDEOGRAPHIC_SPACE}b: 1\n" to "2: indented with another character than a space",
                "a: 1\n${BOM}b: 2\n" to "2: a key this does not read '${BOM}b: 2'",
                "a: |x\n  y\n" to "1: a block scalar header '|x'",
                "a: |-+\n  y\n" to "1: a block scalar header '|-+'",
                "a:\n    b: 1\n  c: 2\n" to "3: cannot place 'c: 2'",
                // A key is a plain word right before its colon, once, with nothing before it.
                "if : false\n" to "1: a key this does not read 'if : false'",
                "a: 1\nif : false\n" to "2: a key this does not read 'if : false'",
                "\"if\": false\n" to "1: a key this does not read '\"if\": false'",
                "a: 1\n'if' : false\n" to "2: a key this does not read ''if' : false'",
                "\"a: b\": 1\n" to "1: a key this does not read '\"a: b\": 1'",
                "a: 1\n&k b: 2\n" to "2: a key this does not read '&k b: 2'",
                "a: 1\n!!str b: 2\n" to "2: a key this does not read '!!str b: 2'",
                "a: 1\n*x : 2\n" to "2: a key this does not read '*x : 2'",
                "&k b: 2\n" to "1: an anchor, alias or tag '&k b: 2'",
                "a:\n  <<: *x\n" to "2: a key this does not read '<<: *x'",
                "a: 1\n<< : *x\n" to "2: a key this does not read '<< : *x'",
                "a:\n  ? b\n  : 1\n" to "2: a value this does not read '? b'",
                "a: 1\na: 2\n" to "2: the key 'a' a second time",
                // A value is one line, without node properties; a flow collection only as read above.
                "a: one\n  two\n" to "2: a scalar over several lines",
                "a:\n  - one\n    two\n" to "3: a scalar over several lines",
                "a: %x\n" to "1: a value this does not read '%x'",
                "a: x: y\n" to "1: a key this does not read 'x: y'",
                "a: \"x\" y\n" to "1: a value this does not read '\"x\" y'",
                "a: \"x\n  y\"\n" to "1: a value this does not read '\"x'",
                "a: 'x''\n" to "1: a value this does not read ''x'''",
                "a: [x,\n  y]\n" to "1: a flow collection this does not read '[x,'",
                "a: {x: 1,\n  y: 2}\n" to "1: a flow collection this does not read '{x: 1,'",
                "a: {b: c}\n" to "1: a flow collection this does not read '{b: c}'",
                "a: [[x, y]]\n" to "1: a flow collection this does not read '[[x, y]]'",
                "a: [[x, y]\n  , [z]]\n" to "1: a flow collection this does not read '[[x, y]'",
                "a: {b: {c: 1}\n  , d: 2}\n" to "1: a flow collection this does not read '{b: {c: 1}'",
                "a: [*x, b]\n" to "1: a flow collection this does not read '[*x, b]'",
                "a: [!!str x]\n" to "1: a flow collection this does not read '[!!str x]'",
                "a: {<<: *x}\n" to "1: a flow collection this does not read '{<<: *x}'",
                "a: [\"x]\", y]\n" to "1: a flow collection this does not read '[\"x]\", y]'",
                // A double-quoted scalar has no escapes: this would not undo them as YAML does.
                "c: \"k: v$BS\" #\"\n" to "1: a backslash in a double-quoted scalar '\"k: v$BS\" #\"'",
                "a: \"x${BS}ty\"\n" to "1: a backslash in a double-quoted scalar '\"x${BS}ty\"'",
                "a:\n  - \"x $BS\"y$BS\"\" # c\n" to "2: a backslash in a double-quoted scalar '\"x $BS\"y$BS\"\" # c'",
                "a: [\"x${BS}ty\"]\n" to "1: a flow collection this does not read '[\"x${BS}ty\"]'",
                // A block scalar's lines are indented at least as deep as its first, so a tab cannot
                // stand inside its indentation.
                "a: |\n    x\n  y\nb: 1\n" to "3: a block scalar line indented less than its first",
                "a: |\n    x\n  # c\n    y\n" to "3: a block scalar line indented less than its first",
                "a: |\n    x\n  \ty\n" to "3: a block scalar line indented less than its first",
                "a: |\n  x\n\tb: 1\n" to "3: indented with a tab",
                "a:\n  - |\n      x\n    y\n" to "4: a block scalar line indented less than its first",
                // A folded block scalar is not its lines: YAML folds them into fewer.
                "a: >\n  x\n" to "1: $FOLDED'>'$ONLY_LITERAL",
                "a: 1\nb: >-\n  x\n  y\n" to "2: $FOLDED'>-'$ONLY_LITERAL",
                "a: >2 # c\n  x\n" to "1: $FOLDED'>2 # c'$ONLY_LITERAL",
                "a: >-+\n  y\n" to "1: $FOLDED'>-+'$ONLY_LITERAL",
                "a:\n  - >\n    x\n" to "2: $FOLDED'>'$ONLY_LITERAL",
                "a:\n  - b: 1\n    c: >+\n      x\n" to "3: $FOLDED'>+'$ONLY_LITERAL",
            )
        val messages =
            refused.mapValues { (text, _) ->
                runCatching { YamlBlocks(text).read() }.exceptionOrNull()?.let { (it as GradleException).message }
            }
        assertEquals(refused.mapValues { "$CI_WORKFLOW:${it.value}" }, messages)
    }

    @Test
    fun aByteOrderMarkAtTheStartIsLeftOut() {
        assertEquals(mapOf("a" to "1", "b" to "2"), read("${BOM}a: 1\nb: 2\n"))
    }

    @Test
    fun theRealWorkflowReadsAsItsJobsAndTheirSteps() {
        val real = File(checkNotNull(System.getProperty("phoneagent.ciWorkflow"))).readText()
        val jobs = assertInstanceOf(Map::class.java, read(real))["jobs"] as Map<*, *>
        assertEquals(listOf("static", "core", "app", "privileged-build", "all-checks-passed"), jobs.keys.toList())
        val gate = jobs["all-checks-passed"] as Map<*, *>
        assertEquals("[static, core, app, privileged-build]", gate["needs"])
        val steps = (jobs["privileged-build"] as Map<*, *>)["steps"] as List<*>
        val protocol =
            steps.single {
                (it as Map<*, *>)["run"].toString().contains(
                    "verifyPrivilegedProtocol",
                )
            } as Map<*, *>
        assertEquals(setOf("name", "env", "run"), protocol.keys)
        assertEquals(
            7,
            protocol["run"]
                .toString()
                .lines()
                .filter { it.isNotBlank() }
                .size,
        )
    }
}

/** A backslash. */
private const val BS = "\\"

private const val FOLDED = "a folded block scalar "

/** U+00A0, a no-break space. */
private val NBSP = Char(0xA0)

/** U+3000, a space as wide as an ideograph. */
private val IDEOGRAPHIC_SPACE = Char(0x3000)

/** U+FEFF, a byte order mark. */
private val BOM = Char(0xFEFF)

private const val ONLY_LITERAL = "; only literal ones ('|') are read"
