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
            val b = kotlin.text.Regex(pattern = "${BS}${BS}d", option = RegexOption.LITERAL)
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
    fun `a regex in the code of a template is read, with the names that code binds`() {
        // reports/wp-icu/r2/codex-evidence/new-probes/Template.kt, then nested, raw and binding forms.
        val other = "B.kt" to "const val cut = \"x\"\nconst val each = \"x\"\nconst val DOT = \"a.b\"\n"
        val source =
            """
            internal fun templateProbe(s: String): String = "${'$'}{Regex("${BS}${BS}s+").matches(s)}"
            val b = "x${'$'}{"y${'$'}{Regex("a.b")}"}"
            val c = ""${'"'}${'$'}{Regex("x$", RegexOption.IGNORE_CASE)}""${'"'}
            fun d() = "${'$'}{run { val cut = "${BS}${BS}s"; Regex(cut) }}"
            fun e() = "${'$'}{listOf("a").map { each -> Regex(each) }}"
            fun f(import: String) = "${'$'}import"
            val g = Regex(DOT)
            """.trimIndent()
        assertEquals(
            listOf("1 ${BS}s", "2 .", "3 $", "4 unresolved", "5 unresolved", "7 .", "3 RegexOption.IGNORE_CASE"),
            found(source, other),
        )
    }

    @Test
    fun `a name bound in the code of a template inside a template does not resolve`() {
        // claude-r3 S3 (OWN-B): reports/wp-icu/claude-r3-evidence/probes/N1NestedBinding.kt, with N0Const.kt.
        val other = "B.kt" to "const val cut = \"x\"\n"
        val source =
            """
            fun n1() = "a${'$'}{"b${'$'}{run { val cut = "${BS}${BS}s+"; Regex(cut) }}"}"
            """.trimIndent()
        assertEquals(listOf("1 unresolved"), found(source, other))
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
    fun `constants resolve from the file, its package and by object or package, through templates and plus`() {
        val spaces =
            "t/Spaces.kt" to
                "package t\n\nconst val SP = \" \\t\"\nconst val ESCAPED = \"$BS$BS\" + \"s\"\n" +
                "object Marks { const val END = \"x$\" }\nval LOOSE = \"a.b\"\n"
        val source =
            """
            package t

            private val A = Regex("[${'$'}SP]+")
            private val B = Regex("[${'$'}{Marks.END}]" + TAIL)
            private const val TAIL: String = "x${'$'}{'${'$'}'}"
            private val C = Regex(ESCAPED)
            private val D = Regex("${'$'}{SP + ESCAPED}")
            private val E = Regex(t.ESCAPED)
            class K {
                companion object { const val DOT = "a.b" }
                val r = Regex(DOT)
            }
            private val F = Regex(K.DOT)
            private val OWN = "a.b"
            private val G = Regex(OWN)
            private val H = Regex(LOOSE)
            """.trimIndent()
        assertEquals(
            listOf("4 $", "6 ${BS}s", "7 ${BS}s", "8 ${BS}s", "11 .", "13 .", "15 .", "16 unresolved"),
            found(source, spaces),
        )
    }

    @Test
    fun `a constant of another package resolves only where the file imports it`() {
        val words =
            "a/Words.kt" to
                "package a\n\nconst val WS = \"$BS$BS\" + \"s\"\nobject Words { const val DOT = \"a.b\" }\n" +
                "val LOOSE = \"a.b\"\nobject Loose { val DOT = \"a.b\" }\n"
        val files =
            mapOf(
                words,
                "b/B.kt" to
                    "package b\n\nimport a.WS\nimport a.Words.DOT\nimport a.LOOSE\n\nval x = Regex(WS)\n" +
                    "val y = Regex(DOT)\nval z = Regex(LOOSE)\nval w = Regex(a.Loose.DOT)\n",
                "c/C.kt" to "package c\n\nimport a.*\n\nval x = Regex(WS)\n",
                "d/D.kt" to "package d\n\nval x = Regex(WS)\nval y = Regex(DOT)\n",
            )
        assertEquals(
            listOf("b/B.kt:7 ${BS}s", "b/B.kt:8 .", "b/B.kt:9 unresolved", "b/B.kt:10 unresolved") +
                listOf("c/C.kt:5 ${BS}s", "d/D.kt:3 unresolved", "d/D.kt:4 unresolved"),
            RegexPortability.check(files, emptyList()).findings.map { "${it.file}:${it.line} ${it.construct}" },
        )
    }

    @Test
    fun `a name the file also binds otherwise does not resolve, though a constant of that name is in scope`() {
        val names = listOf("sep", "cut", "each", "v", "p", "r", "z", "h", "w")
        val constants = "B.kt" to names.joinToString("\n") { "const val $it = \"x\"" } + "\nconst val OK = \"x\"\n"
        val source =
            """
            fun a(sep: String) = Regex(sep)
            fun b() { val cut = "x"; Regex(cut) }
            val c = listOf("x").map { each -> Regex(each) }
            val d = mapOf("a" to "b").map { (k, v) -> Regex(v) }
            fun e() { for (p in listOf("x")) Regex(p) }
            fun f() { val (q, r) = "a" to "b"; Regex(r) }
            fun g() = try { 1 } catch (z: Exception) { Regex(z) }
            class H(val h: String) { val r2 = Regex(h) }
            class I { var y = ""
                set(w) { Regex(w) } }
            val ok = Regex(OK)
            """.trimIndent()
        assertEquals((1..10).filter { it != 9 }.map { "$it unresolved" }, found(source, constants))
    }

    @Test
    fun `a var, an overridable or computed val and an if do not resolve`() {
        val other =
            "B.kt" to
                listOf("V", "L", "G", "IF", "O", "OV", "AC").joinToString("") { "const val $it = \"x\"\n" }
        val source =
            """
            var V = "x"
            val L by lazy { "x" }
            val G: String get() = "x"
            val IF = if (on) "${BS}${BS}s" else ","
            open class K { open val O = "x"
                val k = Regex(O) }
            val a = Regex(V)
            val b = Regex(L)
            val c = Regex(G)
            val d = Regex(IF)
            class P : K() { override val OV = "x"
                val p = Regex(OV) }
            actual val AC = "x"
            val e = Regex(AC)
            """.trimIndent()
        assertEquals((6..10).map { "$it unresolved" } + "12 unresolved" + "14 unresolved", found(source, other))
    }

    @Test
    fun `a val with a getter does not resolve, though it has a value`() {
        // reports/wp-icu/r2/codex-evidence/new-probes/Getter.kt, then the other ways to write a getter.
        val source =
            """
            private val computed: String = "x"
                get() = field + "${BS}${BS}s+"
            internal fun getterProbe(): Regex = Regex(computed)
            val sameLine = "x"; get() = field + "."
            val a = Regex(sameLine)
            val annotated = "x"
                @Suppress("x") get() { return field + "." }
            val b = Regex(annotated)
            private val hidden = "x"
                private get() = field + "."
            val c = Regex(hidden)
            val plain = "a.b"
            @get:JvmName("other") val other = "x"
            val d = Regex(plain)
            """.trimIndent()
        assertEquals(listOf("3 unresolved", "5 unresolved", "8 unresolved", "11 unresolved", "14 ."), found(source))
    }

    @Test
    fun `a get with no body keeps the value, a getter after an annotation with a use-site target does not`() {
        // `@get:` before a getter does not compile (claude-r4 N2): the second half pins only that the getter
        // check reads past a use-site target, which code that compiles has before a property alone.
        val source =
            """
            private val bare = "a.b"
                private get
            val a = Regex(bare)
            val targeted = "x"
                @get:Suppress("x") get() = field + "."
            val b = Regex(targeted)
            """.trimIndent()
        assertEquals(listOf("3 .", "6 unresolved"), found(source))
    }

    @Test
    fun `a getter after annotations in brackets does not resolve`() {
        // reports/wp-icu/claude-r3-evidence/probes/G1MultiAnnotation.kt, then two annotations in brackets
        // (claude-r4-evidence/probes-s2/G16BracketsTwo.kt) and brackets inside. `@get:[…]` before a getter
        // does not compile ("'@get:' annotations can only be applied to property declarations", claude-r4 N2).
        val source =
            """
            private val g1: String = "x"
                @[Suppress("x")] get() = field + "${BS}${BS}s+"
            val a = Regex(g1)
            val two = "x"
                @[Suppress("x") Synchronized] get() = field + "."
            val b = Regex(two)
            val nested = "x"
                @[Suppress(names = ["x"])] get() = field + "."
            val c = Regex(nested)
            val plain = "a.b"
            @[JvmField] val other = "x"
            val d = Regex(plain)
            """.trimIndent()
        assertEquals(listOf("3 unresolved", "6 unresolved", "9 unresolved", "12 ."), found(source))
    }

    @Test
    fun `a getter after a qualified annotation does not resolve`() {
        // claude-r3 S3 (OWN-A): reports/wp-icu/claude-r3-evidence/probes/G10QualifiedAnnotations.kt.
        val source =
            """
            private val g10: String = "x"
                @kotlin.Suppress("x") @Deprecated("y") private get() = field + "${BS}${BS}s+"
            val a = Regex(g10)
            """.trimIndent()
        assertEquals(listOf("3 unresolved"), found(source))
    }

    @Test
    fun `options must be named as such, or the regex is unresolved`() {
        val source =
            """
            val a = Regex("a", RegexOption.LITERAL)
            val b = Regex("a", setOf(RegexOption.LITERAL, RegexOption.IGNORE_CASE))
            val c = Regex("a", opt)
            val d = Pattern.compile("a", 2)
            val e = Pattern.compile("a", flags)
            val f = java.util.regex.Pattern.compile("a", java.util.regex.Pattern.LITERAL or Pattern.UNIX_LINES)
            val g = "a".toRegex(RegexOption.LITERAL)
            val h = "a".toRegex(opt)
            val i = "a".toPattern(0)
            val j = Regex(
                "a",
            )
            val k = Regex("a", Opt.IGNORE_CASE)
            val l = Pattern.matches("a", input)
            val m = Regex("a", option = RegexOption.LITERAL)
            val n = "a".toPattern(Pattern.LITERAL)
            val o = Regex("a", setOf(RegexOption.LITERAL, opt))
            """.trimIndent()
        assertEquals(
            listOf(3, 4, 5, 8, 9, 13, 17).map { "$it unresolved" } + "2 RegexOption.IGNORE_CASE",
            found(source),
        )
    }

    @Test
    fun `a typealias or an import under which a regex goes by another name is reported`() {
        val source =
            """
            import java.util.regex.Pattern as JPattern
            import kotlin.text.RegexOption as Opt
            import kotlin.text.toRegex as rx
            import java.util.regex.Pattern.compile
            import java.util.regex.Pattern.*
            import java.util.regex.Pattern
            import kotlin.text.Regex.Companion.escape
            import java.util.Scanner as Sc
            typealias Rx = Regex
            private typealias P = java.util.regex.Pattern
            typealias Make = (String) -> Regex
            typealias Names = List<String>
            """.trimIndent()
        assertEquals(
            listOf("9 typealias", "10 typealias") + listOf(1, 2, 3, 4, 5, 8).map { "$it import" },
            found(source),
        )
    }

    @Test
    fun `a Scanner's pattern arguments are read whatever the receiver, calls no Scanner has are not`() {
        val scanner =
            """
            import java.util.Scanner
            val a = Scanner(s).useDelimiter("${BS}${BS}s*,")
            val b = scanner.findInLine("a.b")
            val c = scanner.findWithinHorizon("x$", 0)
            val d = scanner.skip("${BS}${BS}d")
            val e = scanner.next(token)
            val f = scanner.hasNext()
            val g = scanner.useDelimiter(sep)
            """.trimIndent()
        val other =
            "val a = window.next(fragment)\nval b = buffer.skip(1)\nval c = calls.skip(it, max)\n" +
                "val d = it.next(\"a.b\")\nval e = it.next()\nval f = it.hasNext(a.trim())\n"
        val files = mapOf("A.kt" to scanner, "B.kt" to other)
        assertEquals(
            listOf("A.kt:2 ${BS}s", "A.kt:3 .", "A.kt:4 $", "A.kt:5 ${BS}d") +
                listOf("A.kt:6 unresolved", "A.kt:8 unresolved", "B.kt:1 unresolved", "B.kt:4 .", "B.kt:6 unresolved"),
            RegexPortability.check(files, emptyList()).findings.map { "${it.file}:${it.line} ${it.construct}" },
        )
    }

    @Test
    fun `a Scanner from another file is read, though the file calling it does not name Scanner`() {
        // reports/wp-icu/r2/codex-evidence/new-probes/{Factory,ScannerUse}.kt, with hasNext and skip.
        val factory =
            "Factory.kt" to
                "package dev.phoneagent.core.reviewprobe\n" +
                "internal fun scannerFor(s: String): java.util.Scanner = java.util.Scanner(s)\n" +
                "internal const val SEP: String = \"$BS$BS\" + \"s+\"\n"
        val use =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun scannerProbe(s: String): String = scannerFor(s).next(SEP)
            internal fun hasProbe(s: String): Boolean = scannerFor(s).hasNext(SEP)
            internal fun skipProbe(s: String) = scannerFor(s).skip(SEP)
            internal fun named(s: String) = scannerFor(s).next(pattern = SEP)
            internal fun trailing(s: String) = scannerFor(s).skip(SEP,)
            internal fun unknown(s: String, sep: String) = scannerFor(s).next(sep)
            """.trimIndent()
        assertEquals(
            listOf(2, 3, 4, 5, 6).map { "$it ${BS}s" } + "7 unresolved",
            found(use, factory),
        )
    }

    @Test
    fun `the review's seven ways around the check are reported`() {
        // reports/wp-icu/claude-r1-evidence/probes/checker/ReviewEvasion{A,B,C}.kt, as the review wrote them.
        val a =
            """
            package dev.phoneagent.core.reviewprobe

            import java.util.Scanner
            import java.util.regex.Pattern as JPattern
            import kotlin.text.RegexOption as Opt

            private typealias Rx = Regex

            internal object ReviewEvasions {
                val viaTypealias: Rx = Rx("${BS}${BS}s+")
                val viaImportAlias: JPattern = JPattern.compile("${BS}${BS}d+")
                val viaOptionAlias: Regex = Regex("card", Opt.IGNORE_CASE)
                val viaNumericFlag: JPattern = java.util.regex.Pattern.compile("card", 2)
                val viaParameter: Regex = splitOn("${BS}${BS}b")

                fun fields(s: String): List<String> =
                    Scanner(s).useDelimiter("${BS}${BS}s*,${BS}${BS}s*").asSequence().toList()
            }
            """.trimIndent()
        val b =
            """
            package dev.phoneagent.core.reviewprobe

            internal fun splitOn(sep: String): Regex = Regex(sep)

            internal fun pieces(
                s: String,
                wide: Boolean,
            ): List<String> {
                val sep = if (wide) "${BS}${BS}s+" else ","
                return s.split(Regex(sep))
            }
            """.trimIndent()
        val c = "package dev.phoneagent.core.reviewprobe\n\ninternal val sep: String = \", \"\n"
        val files = mapOf("A.kt" to a, "B.kt" to b, "C.kt" to c)
        assertEquals(
            listOf(
                "A.kt:12 unresolved",
                "A.kt:13 unresolved",
                "A.kt:17 ${BS}s",
                "B.kt:3 unresolved",
                "B.kt:10 unresolved",
                "A.kt:7 typealias",
                "A.kt:4 import",
                "A.kt:5 import",
            ),
            RegexPortability.check(files, emptyList()).findings.map { "${it.file}:${it.line} ${it.construct}" },
        )
    }

    @Test
    fun `a name with two values or one that refers back to itself does not resolve`() {
        val other = "B.kt" to "const val SP = \"x\"\n"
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
                "C.kt" to "const val SAME = \"a\"",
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
        val renames = listOf("typealias R = Regex", "import java.util.regex.Pattern as P")
        val canary = (regexes + options + renames + "val u = Regex(x.y())").joinToString("\n")
        val withoutSpace = canary.lines().filterNot { it.contains("a${BS}sb") }.joinToString("\n")
        assertNull(RegexPortability.canaryProblem(canary, all))
        assertNull(
            RegexPortability.canaryProblem(
                "import s.LOOSE\n$canary\nval c = Regex(LOOSE)",
                all,
                "package s\n\nval LOOSE = \"a\"\n",
            ),
            "a val of another file is unresolved, so the line reports",
        )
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
                Triple(
                    "a line that reports nothing",
                    RegexPortability.canaryProblem("import java.util.regex.Pattern\n$canary\nval quiet = 1", all),
                    "${canary.lines().size + 2}",
                ),
                Triple(
                    "a line on a val of the support file that is a constant there",
                    RegexPortability.canaryProblem(
                        "import s.LOOSE\n$canary\nval c = Regex(LOOSE)",
                        all,
                        "package s\n\nconst val LOOSE = \"a\"\n",
                    ),
                    "${canary.lines().size + 2}",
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
