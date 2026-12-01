package dev.phoneagent.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A backslash, so the test data needs no escapes of its own. */
private const val BS = "\\"

/** A Scanner and a pattern from another file of the same package, as the review's probes have them. */
private val FACTORY =
    "Factory.kt" to
        "package dev.phoneagent.core.reviewprobe\n" +
        "internal fun scannerFor(s: String): java.util.Scanner = java.util.Scanner(s)\n" +
        "internal const val SEP: String = \"$BS$BS\" + \"s+\"\n"

/** How a regex is read when its call has no receiver written, or is a reference (claude-r3.md S1). */
class RegexPortabilityReceiverTest {
    /** The constructs reported for a file holding [source] next to [FACTORY], as `line construct`. */
    private fun found(source: String): List<String> =
        RegexPortability
            .check(mapOf("A.kt" to source, FACTORY), emptyList())
            .findings
            .filter { it.file == "A.kt" }
            .map { "${it.line} ${it.construct}" }

    @Test
    fun `a call on an implicit receiver reads its pattern as one on a receiver does`() {
        // reports/wp-icu/claude-r3-evidence/probes/{S3With,S4Extension,S5Run,S6Apply,R1WithToRegex,R2RunToPattern}.kt,
        // then each name once.
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun s3(s: String): String = with(scannerFor(s)) { next(SEP) }
            internal fun java.util.Scanner.word(): String = next(SEP)
            internal fun s5(s: String): java.util.Scanner = scannerFor(s).run { skip(SEP) }
            internal fun s6(s: String): java.util.Scanner = scannerFor(s).apply { useDelimiter(SEP) }
            internal fun has(s: String): Boolean = with(scannerFor(s)) { hasNext(SEP) }
            internal fun line(s: String): String? = with(scannerFor(s)) { findInLine(SEP) }
            internal fun ahead(s: String): String? = with(scannerFor(s)) { findWithinHorizon(SEP, 0) }
            internal fun r1(): Regex = with("${BS}${BS}s+") { toRegex() }
            internal fun r2(): java.util.regex.Pattern = "${BS}${BS}s+".run { toPattern() }
            internal fun unknown(s: String, sep: String): String = with(scannerFor(s)) { next(sep) }
            """.trimIndent()
        assertEquals(
            (2..8).map { "$it ${BS}s" } + listOf("9 unresolved", "10 unresolved", "11 unresolved"),
            found(source),
        )
    }

    @Test
    fun `a call on an implicit receiver after an elvis is read as one`() {
        // claude-r4.md S1: reports/wp-icu/claude-r4-evidence/probes-miss/{V05ElvisNext,V06ElvisToRegex,V17ElvisNewline}.kt.
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun v5(s: String, cached: String?): String = with(scannerFor(s)) { cached ?: next(SEP) }
            internal fun v6(cached: Regex?): Regex = with("${BS}${BS}s+") { cached ?: toRegex() }
            internal fun v17(s: String, cached: String?): String = with(scannerFor(s)) {
                cached
                    ?: next(SEP)
            }
            """.trimIndent()
        assertEquals(listOf("2 ${BS}s", "3 unresolved", "6 ${BS}s"), found(source))
    }

    @Test
    fun `a reference to a Scanner's pattern call or to Pattern's matches is unresolved`() {
        // reports/wp-icu/claude-r3-evidence/probes/{S1NextRef,S2DelimiterRef,S9HasNextRef,R6PatternMatchesRef}.kt,
        // then each name once.
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun s1(s: String): List<String> = listOf(SEP).map(scannerFor(s)::next)
            internal fun s2(s: String): Unit = scannerFor(s).let { sc -> listOf(SEP).forEach(sc::useDelimiter) }
            internal fun s9(s: String): Boolean = listOf(SEP).all(scannerFor(s)::hasNext)
            internal fun skips(s: String) = listOf(SEP).map(scannerFor(s)::skip)
            internal fun lines(s: String) = listOf(SEP).map(scannerFor(s)::findInLine)
            internal fun aheads(s: String): (String, Int) -> String? = scannerFor(s)::findWithinHorizon
            internal fun r6(s: String): Boolean = listOf("x").any { p -> java.util.regex.Pattern::matches.invoke(p, s) }
            """.trimIndent()
        assertEquals((2..8).map { "$it unresolved" }, found(source))
    }

    @Test
    fun `a fun declared by the name of a pattern call is no call`() {
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun next(fragment: String): String = fragment
            internal fun Window.skip(count: Long): Long = count
            internal fun dev.phoneagent.Window.hasNext(fragment: String): Boolean = true
            internal fun String.toRegex(): Regex = Regex.fromLiteral(this)
            """.trimIndent()
        assertEquals(emptyList<String>(), found(source))
    }

    @Test
    fun `a trailing lambda, no argument, two or a number is no Scanner's call, nor is Regex's own matches`() {
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal val parts = names.all(PART::matches)
            internal val keyed = window.next(KEY) { it + 1 }
            internal val bare = next(DevicePort.SNAPSHOT) { recorded -> recorded }
            internal val none = next()
            internal val two = fields.any { next(element, it) }
            internal val number = skip(1)
            """.trimIndent()
        assertEquals(emptyList<String>(), found(source))
    }

    @Test
    fun `an argument that starts with a number but goes on is a pattern that cannot be read`() {
        // reports/wp-icu/catchup/codex-review.md S1: catchup/codex-evidence/probes/{P01NumericNext,P02NumericSkip,
        // P03NumericHasNext,P04ExplicitNumeric}.kt, each name on an implicit and on a written receiver, then
        // arithmetic, a fraction that goes on, and a number's property.
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun p01(s: String): String = with(scannerFor(s)) { next(0.toString() + "${BS}${BS}w+") }
            internal fun p02(s: String): java.util.Scanner = with(scannerFor(s)) { skip(0.toString() + "${BS}${BS}s+") }
            internal fun p03(s: String): Boolean = with(scannerFor(s)) { hasNext(0.toString() + "${BS}${BS}b") }
            internal fun p04(s: String): String = scannerFor(s).next(0.toString() + "${BS}${BS}w+")
            internal fun skips(s: String): java.util.Scanner = scannerFor(s).skip(0.toString() + "${BS}${BS}s+")
            internal fun has(s: String): Boolean = scannerFor(s).hasNext(0.toString() + "${BS}${BS}b")
            internal fun sum(s: String, n: Long): Long = s.byteInputStream().run { skip(1 + n) }
            internal fun product(s: String): Long = s.byteInputStream().run { skip(2 * 1024) }
            internal fun fraction(s: String): String = scannerFor(s).next(1.5.toString() + SEP)
            internal fun property(s: String): String = with(scannerFor(s)) { next(1.sep) }
            """.trimIndent()
        assertEquals((2..11).map { "$it unresolved" }, found(source))
    }

    @Test
    fun `a number alone is no Scanner's argument, on any receiver`() {
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal fun one(s: String): Long = s.byteInputStream().skip(1)
            internal fun long(s: String): Long = s.byteInputStream().run { skip(1L) }
            internal fun hex(s: String): Long = s.byteInputStream().run { skip(0x10) }
            internal fun grouped(s: String): Long = s.byteInputStream().run { skip(1_000) }
            internal fun fraction(steps: Steps): Double = with(steps) { next(1.5) }
            internal fun pair(steps: Steps): Int = steps.skip(1, 2)
            """.trimIndent()
        assertEquals(emptyList<String>(), found(source))
    }

    @Test
    fun `a name in backticks is no number, nor the fraction of one`() {
        // reports/wp-icu/r5/codex.md S1: r5/codex-evidence/probes/{A01DigitProperty,A02DigitName,A05NumericContinuations}.kt,
        // each name of A01 on an implicit and on a written receiver.
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            private val Int.`2`: String get() = "${BS}${BS}w+"
            private val Int.`2e3`: String get() = "${BS}${BS}s+"
            internal fun n(s: String): String = with(scannerFor(s)) { next(1.`2`) }
            internal fun k(s: String): java.util.Scanner = with(scannerFor(s)) { skip(1.`2`) }
            internal fun h(s: String): Boolean = with(scannerFor(s)) { hasNext(1.`2`) }
            internal fun en(s: String): String = scannerFor(s).next(1.`2`)
            internal fun ek(s: String): java.util.Scanner = scannerFor(s).skip(1.`2`)
            internal fun eh(s: String): Boolean = scannerFor(s).hasNext(1.`2`)
            internal fun a02(s: String, `1`: String): String = scannerFor(s).next(`1`)
            internal fun bare(s: String, `1`: String): String = with(scannerFor(s)) { next(`1`) }
            internal fun a05(s: String): String = with(scannerFor(s)) { next(1.`2e3`) }
            """.trimIndent()
        assertEquals((4..12).map { "$it unresolved" }, found(source))
    }

    @Test
    fun `a call with no receiver named as a fun of its file is no finding when its pattern cannot be read`() {
        // The shape of ToolServer.accept on wp/10-toolserver (b373773c), one in a template's code, and
        // one by a name whose Scanner call reads its first argument, findInLine (claude-r4 N1).
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            internal class Server {
                private fun next(socket: Socket): Socket? = socket
                internal fun accept(listening: Listening): Socket? = next(listening.socket)
                internal fun said(listening: Listening): String = "${'$'}{next(listening.socket)}"
                private fun findInLine(key: Key): Key = key
                internal fun line(listening: Listening): Key = findInLine(listening.key)
            }
            internal fun String.toPattern(): String = this
            internal val own = "a".run { toPattern() }
            """.trimIndent()
        assertEquals(emptyList<String>(), found(source))
    }

    @Test
    fun `a call with no receiver named as a fun of its file is checked when its pattern can be read`() {
        // claude-r4.md S2: reports/wp-icu/claude-r4-evidence/probes-miss/{V07UnrelatedFun,V10IteratorOverScanner}.kt.
        val source =
            """
            package dev.phoneagent.core.reviewprobe
            private fun next(x: Any): String = x.toString()
            internal fun v7(s: String): String = with(scannerFor(s)) { next(SEP) }
            internal fun v7b(): String = next(1)
            internal fun java.util.Scanner.words(): Iterator<String> = object : Iterator<String> {
                override fun hasNext(): Boolean = hasNext(SEP)
                override fun next(): String = next(SEP)
            }
            """.trimIndent()
        assertEquals(listOf("3 ${BS}s", "6 ${BS}s", "7 ${BS}s"), found(source))
    }
}
