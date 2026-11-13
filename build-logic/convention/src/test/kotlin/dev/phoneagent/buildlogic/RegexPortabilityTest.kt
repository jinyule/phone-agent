package dev.phoneagent.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows

/** A backslash, so the test data needs no escapes of its own. */
private const val BS = "\\"

class RegexPortabilityTest {
    /** The constructs reported for a file holding [source], as `line construct`. */
    private fun found(
        source: String,
        vararg others: Pair<String, String>,
    ): List<String> =
        RegexPortability
            .check(mapOf("A.kt" to source) + others, emptyList())
            .findings
            .filter { it.file == "A.kt" }
            .map { "${it.line} ${it.construct}" }

    @Test
    fun `each construct that reads differently is reported, with nothing else`() {
        assertAll(
            CASES.map { (pattern, construct) ->
                { assertEquals(setOf(construct), RegexPortability.constructs(pattern).keys, pattern) }
            },
        )
    }

    @Test
    fun `explicit classes, categories and the escapes both engines share report nothing`() {
        val clean =
            listOf(
                "(?<![A-Za-z0-9_])(?:SSLV3|TLSV1)_[A-Z_]+",
                "[0-9]{4}-[0-9]{2}-[0-9]{2}",
                "[0-9]{2,}x{3,5}",
                "${BS}p{Nd}+${BS}P{L}[${BS}p{Zs}${BS}p{Mn}]",
                "a$BS{b$BS}",
                "[$BS-()]",
                "[+.$]",
                "$BS.$BS$$BS^",
                "${BS}Qa.b}${BS}s${BS}E",
                "${BS}x{2028}${BS}x0B${BS}u2028${BS}t${BS}n${BS}r${BS}f${BS}e${BS}a${BS}0101",
                "(?<name>a)${BS}k<name>${BS}1",
                "(?:a|b)*+(?=c)(?!d)(?<=e)(?<!f)(?>g)",
                "^x${BS}z${BS}A${BS}G",
                "[^ ${BS}t${BS}n${BS}x0B${BS}f${BS}r]+",
            )
        assertAll(
            clean.map { pattern ->
                { assertEquals(emptyMap<String, String>(), RegexPortability.constructs(pattern), pattern) }
            },
        )
    }

    @Test
    fun `every way of building a regex is read, on the line it starts`() {
        val source =
            """
            import java.util.regex.Pattern
            val a = Regex("${BS}${BS}s")
            val b = kotlin.text.Regex(pattern = "${BS}${BS}d", option = x)
            val c = "${BS}${BS}w".toRegex()
            val d = Pattern.compile(""${'"'}${BS}b""${'"'})
            val e = Pattern.matches("x$", input)
            val f = input.matches("a.b")
            val g = "a}".toPattern()
            val h = NAME.toRegex()
            val NAME = "(?i)x"
            """.trimIndent()
        assertEquals(
            listOf("2 \\s", "3 \\d", "4 \\w", "5 \\b", "6 $", "7 .", "8 }", "9 (?flags)"),
            found(source),
        )
    }

    @Test
    fun `a pattern built any other way is unresolved`() {
        val source =
            """
            val a = Regex(WORDS.joinToString("|"))
            val b = Regex(buildString { append("x") })
            val c = words.map(::Regex)
            val d = names.map(Pattern::compile)
            val e = Regex(pattern)
            val f = (A + B).toRegex()
            val g = Regex("a" + x.trim())
            val h = Regex(LIST[0])
            val i = Regex(if (on) "a" else "b")
            val j = Regex("a" + UNKNOWN)
            val k = Regex("${'$'}{x.length}")
            """.trimIndent()
        assertEquals((1..11).map { "$it unresolved" }, found(source))
    }

    @Test
    fun `constants are found by simple name in any file, through templates and plus`() {
        val spaces = "Spaces.kt" to "package t\n\nconst val SP = \" \\t\"\nval ESCAPED = \"$BS$BS\" + \"s\"\n"
        val source =
            """
            private val A = Regex("[${'$'}SP]+")
            private val B = Regex("[${'$'}{Spaces.SP}]" + TAIL)
            private const val TAIL: String = "x${'$'}{'${'$'}'}"
            private val C = Regex(ESCAPED)
            private val D = Regex("${'$'}{SP + ESCAPED}")
            """.trimIndent()
        assertEquals(listOf("2 $", "4 \\s", "5 \\s"), found(source, spaces))
    }

    @Test
    fun `a name with two values or one that refers back to itself does not resolve`() {
        val other = "B.kt" to "val SP = \"x\"\n"
        val source =
            """
            val SP = " "
            val LOOP = "a" + LOOP
            val TRIMMED = "a"
                .trimIndent()
            val A = Regex(SP)
            val B = Regex(LOOP)
            val C = Regex(TRIMMED)
            val SAME = "a"
            val D = Regex(SAME)
            """.trimIndent()
        assertEquals(
            listOf("5 unresolved", "6 unresolved", "7 unresolved"),
            found(
                source,
                other,
                "C.kt" to "val SAME = \"a\"",
            ),
        )
    }

    @Test
    fun `comments, strings outside a regex and similar names are no regex`() {
        val source =
            """
            // Regex("\s") in a comment
            /** Regex("\d") in KDoc, /* nested */ Regex("\w") */
            val note = "\\s is whitespace"
            val r: Regex = Regex.escape(x).let { Regex.fromLiteral(it) }
            val m = text.matches(REGEX)
            fun f(x: String) = x.split("\\s")
            """.trimIndent()
        assertEquals(emptyList<String>(), found(source))
    }

    @Test
    fun `options that change how a pattern reads are reported wherever they are named`() {
        val source =
            """
            import kotlin.text.RegexOption.IGNORE_CASE
            val o = setOf(RegexOption.MULTILINE, RegexOption.LITERAL)
            val p = Pattern.compile("a", Pattern.CASE_INSENSITIVE or Pattern.UNIX_LINES)
            """.trimIndent()
        assertEquals(
            listOf("1 RegexOption.IGNORE_CASE", "2 RegexOption.MULTILINE", "3 Pattern.CASE_INSENSITIVE"),
            found(source),
        )
    }

    @Test
    fun `an allowance covers its construct in its file only, and an allowance nothing needs is reported`() {
        val files =
            mapOf(
                "a/A.kt" to "val a = Regex(\"x$\")\nval b = Regex(\"y$\")\n",
                "a/B.kt" to "val c = Regex(\"z$\")\n",
            )
        val allowed =
            RegexPortability.parseAllowances(
                "# header\n\na/A.kt $  # the end of a line is the end\na/A.kt \\s  # was needed once\n",
            )
        val result = RegexPortability.check(files, allowed)
        assertEquals(listOf("a/B.kt:1 $"), result.findings.map { "${it.file}:${it.line} ${it.construct}" })
        assertEquals(listOf(RegexAllowance("a/A.kt", "\\s", "was needed once")), result.unused)
        assertEquals(3, result.sites)
    }

    @Test
    fun `an allowance needs a file, a known construct and a reason`() {
        val bad =
            listOf(
                "a/A.kt $",
                "a/A.kt $ #",
                "a/A.kt  # no construct",
                "a/A.kt ${BS}q  # unknown",
                "a/A.kt $ x  # three",
            )
        assertAll(
            bad.map { line ->
                { assertThrows<IllegalArgumentException>(line) { RegexPortability.parseAllowances(line) } }
            },
        )
    }

    @Test
    fun `a canary that uses every construct passes only with a list of exactly them`() {
        val all = RegexPortability.CONSTRUCTS
        val regexes = CASES.map { (pattern, _) -> "val r = Regex(\"\"\"$pattern\"\"\")" }
        val options = RegexPortability.OPTIONS.map { "val o = $it" }
        val canary = (regexes + options + "val u = Regex(x.y())").joinToString("\n")
        val withoutSpace = canary.lines().filterNot { it.contains("a${BS}sb") }.joinToString("\n")
        assertNull(RegexPortability.canaryProblem(canary, all))
        assertAll(
            listOf(
                Triple(
                    "a construct the canary no longer uses",
                    RegexPortability.canaryProblem(withoutSpace, all),
                    "\\s",
                ),
                Triple("a construct the list misses", RegexPortability.canaryProblem(canary, all - "\\s"), "\\s"),
                Triple(
                    "a construct the check does not know",
                    RegexPortability.canaryProblem(canary, all + "\\q"),
                    "\\q",
                ),
            ).map { (case, problem, construct) ->
                { assertTrue(problem.orEmpty().contains("[$construct]"), "$case: $problem") }
            },
        )
    }
}

/** A pattern for each construct that uses it and nothing else reported. */
private val CASES: List<Pair<String, String>> =
    listOf(
        "a${BS}sb" to "\\s",
        "${BS}S+" to "\\S",
        "[${BS}d]" to "\\d",
        "${BS}D" to "\\D",
        "${BS}w" to "\\w",
        "${BS}W" to "\\W",
        "${BS}bx" to "\\b",
        "${BS}Bx" to "\\B",
        "${BS}h" to "\\h",
        "${BS}H" to "\\H",
        "${BS}v" to "\\v",
        "${BS}V" to "\\V",
        "${BS}R" to "\\R",
        "${BS}X" to "\\X",
        "x${BS}Z" to "\\Z",
        "${BS}cA" to "\\c",
        "${BS}p{IsLatin}" to "\\p",
        "${BS}p{L}${BS}p{Lower}" to "\\p",
        "${BS}pL" to "\\p",
        "${BS}P{javaLowerCase}" to "\\p",
        "${BS}y" to "escape",
        "${BS}K" to "escape",
        "a$BS" to "escape",
        "a.b" to ".",
        "x$" to "$",
        "a{b" to "{",
        "[{]" to "{",
        "a}" to "}",
        "[}]" to "}",
        "(?i)a" to "(?flags)",
        "(?U)a" to "(?flags)",
        "(?-u:a)" to "(?flags)",
        "(?#note)a" to "(?flags)",
        "[[:alpha:]]" to "[:",
        "[:alpha:]" to "[:",
        "[a[b]]" to "[[",
        "[a-z&&b]" to "&&",
        "[a-z--b]" to "--",
    )
