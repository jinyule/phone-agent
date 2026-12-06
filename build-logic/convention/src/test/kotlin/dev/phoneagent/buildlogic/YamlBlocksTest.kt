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
            mapOf("a" to "1", "b" to mapOf("c" to "2", "d" to null), "e" to null, "quoted key" to "3"),
            read("a: 1\nb:\n  c: 2\n  d:\ne:\n\"quoted key\": 3\n"),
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
    fun aPlainScalarGoesOnOverDeeperLines() {
        assertEquals(mapOf("a" to "one\ntwo\nthree", "b" to "c"), read("a: one\n  two\n    three\nb: c\n"))
        assertEquals(mapOf("a" to listOf("one\ntwo", "x")), read("a:\n  - one\n    two\n  - x\n"))
    }

    @Test
    fun aBlockScalarIsItsLinesUpToTheFirstNotDeeperThanItsKey() {
        assertEquals(mapOf("a" to "  x\n\n   y\n", "b" to "z"), read("a: |\n  x\n\n   y\nb: z\n"))
        assertEquals(mapOf("a" to " x\n", "b" to "z"), read("a: >\n x\nb: z\n"))
        assertEquals(
            mapOf("s" to listOf(mapOf("run" to "      x: 1\n      # y\n", "if" to "z"))),
            read("s:\n  - run: |\n      x: 1\n      # y\n    if: z\n"),
        )
        for (header in listOf("|-", "|+", ">-", "|2", ">1-", "|+9", "| # a comment")) {
            assertEquals(mapOf("a" to "   x\n", "b" to "z"), read("a: $header\n   x\nb: z\n"), header)
        }
    }

    @Test
    fun commentsAreLeftOutButAHashInQuotesIsKept() {
        assertEquals(
            mapOf("a" to "x", "b" to mapOf("c" to "y#z")),
            read("# head\na: x # trailing\n   # indented\nb: # after a key\n  c: y#z\n# tail\n"),
        )
        assertEquals(mapOf("a" to "\"x #y\"", "b" to "'x #y'"), read("a: \"x #y\"\nb: 'x #y'\n"))
        assertEquals(mapOf("a" to listOf("x", null)), read("a:\n  - x # trailing\n  - # an empty item\n"))
    }

    @Test
    fun aOneLineFlowCollectionStaysText() {
        assertEquals(mapOf("a" to "[x, y]", "b" to "{c: d}"), read("a: [x, y] # z\nb: {c: d}\n"))
    }

    @Test
    fun whatItDoesNotReadFailsNamingTheLine() {
        val refused =
            mapOf(
                "a: &x 1\nb: 2\n" to "1: an anchor, alias or tag '&x 1'",
                "a: 1\nb: *x\n" to "2: an anchor, alias or tag '*x'",
                "a:\n  - &x\n    b: 1\n" to "2: an anchor, alias or tag '&x'",
                "a:\n  <<: *x\n" to "2: a merge key",
                "a: !!str 1\n" to "1: an anchor, alias or tag '!!str 1'",
                "a: 1\n---\nb: 2\n" to "2: a document marker; one document only",
                "---\na: 1\n" to "1: a document marker; one document only",
                "a: 1\n...\n" to "2: a document marker; one document only",
                "a: [x,\n  y]\n" to "1: a flow sequence over several lines",
                "a: {x: 1,\n  y: 2}\n" to "1: a flow mapping over several lines",
                "a:\n\tb: 1\n" to "2: indented with a tab",
                "a:\n  \tb: 1\n" to "2: indented with a tab",
                "a: |x\n  y\n" to "1: a block scalar header '|x'",
                "a: >-+\n  y\n" to "1: a block scalar header '>-+'",
                "a:\n    b: 1\n  c: 2\n" to "3: cannot place 'c: 2'",
            )
        val messages =
            refused.mapValues { (text, _) ->
                runCatching { YamlBlocks(text).read() }.exceptionOrNull()?.let { (it as GradleException).message }
            }
        assertEquals(refused.mapValues { "$CI_WORKFLOW:${it.value}" }, messages)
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
