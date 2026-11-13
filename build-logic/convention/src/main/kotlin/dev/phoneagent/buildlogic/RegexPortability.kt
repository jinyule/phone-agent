package dev.phoneagent.buildlogic

import dev.phoneagent.buildlogic.KotlinToken.Mark
import dev.phoneagent.buildlogic.KotlinToken.Text
import dev.phoneagent.buildlogic.KotlinToken.Word

/** A regex construct in [file] at [line] that Android reads differently, and what to write instead. */
data class RegexFinding(
    val file: String,
    val line: Int,
    val construct: String,
    val detail: String,
) {
    override fun toString(): String = "$file:$line: `$construct` $detail"
}

/** A construct allowed in one [file] (`exceptions.txt`), and why. */
data class RegexAllowance(
    val file: String,
    val construct: String,
    val reason: String,
)

/**
 * "A regex reads text the same on the JVM and on Android" (engineering-baseline §2). Android's
 * java.util.regex is ICU: its `\s`, `\d`, `\w`, `\b` and POSIX classes are Unicode, it folds case
 * differently, it ends lines at more characters for `.` and `$`, and a literal `}` is a syntax error
 * that crashes the class compiling it. Unit tests run on the JVM and see none of this.
 *
 * Every `Regex(…)`, `toRegex()`, `toPattern()`, `Pattern.compile(…)`, `Pattern.matches(…)` and
 * `String.matches("…")` must have a pattern made of string literals and string constants (`val` or
 * `const val` of literals, templates and `+`, found in any scanned file by simple name). The
 * constructs of [CONSTRUCTS] in it are reported; so is a pattern that cannot be read (`unresolved`)
 * and any of [OPTIONS] named anywhere. A construct a file really needs is listed in `exceptions.txt`
 * with its reason; an entry nothing needs fails too, so the list cannot go stale.
 */
object RegexPortability {
    /** Escapes whose set or meaning differs, and what to write instead. */
    private val ESCAPES: Map<Char, String> =
        mapOf(
            's' to
                "is ASCII whitespace on the JVM, White_Space on Android: write [\$UNICODE_SPACES] or [\$ASCII_SPACES]",
            'S' to "differs as \\s does: write [^\$UNICODE_SPACES]",
            'd' to "is [0-9] on the JVM, every Nd digit on Android: write [0-9] or \\p{Nd}",
            'D' to "differs as \\d does: write [^0-9]",
            'w' to "is ASCII on the JVM, letters and marks of every script on Android: write the class out",
            'W' to "differs as \\w does: write the class out",
            'b' to "reads words by \\w, which differs: write a lookaround such as (?<![A-Za-z0-9_])",
            'B' to "reads words by \\w, which differs: write a lookaround",
            'h' to "is a whitespace set that differs: write the class out",
            'H' to "is a whitespace set that differs: write the class out",
            'v' to "is a line-break set that differs: write the class out",
            'V' to "is a line-break set that differs: write the class out",
            'R' to "is a line-break set that differs: write the alternatives out",
            'X' to "is a grapheme cluster, whose rules differ: do not use it",
            'Z' to "ends before a final line terminator, a set that differs: write \\z",
            'c' to "is a control escape: write \\x or \\u",
        )

    /** Escapes both engines read alike: no set of characters behind them that could differ. */
    private const val SAME_ESCAPES = "tnrfaeAzGE0123456789"

    /** The Unicode general categories, the only `\p{…}` both engines read alike (up to the Unicode version). */
    private val CATEGORIES: Set<String> =
        (
            "L Lu Ll Lt Lm Lo M Mn Mc Me N Nd Nl No P Pc Pd Ps Pe Pi Pf Po " +
                "S Sm Sc Sk So Z Zs Zl Zp C Cc Cf Co Cs Cn"
        ).split(' ').toSet()

    /** Options that change how a pattern reads text, by the class that names them. */
    private val OPTION_NAMES: Map<String, List<String>> =
        mapOf(
            "RegexOption" to listOf("IGNORE_CASE", "MULTILINE", "DOT_MATCHES_ALL", "COMMENTS", "CANON_EQ"),
            "Pattern" to
                listOf("CASE_INSENSITIVE", "UNICODE_CASE", "MULTILINE", "DOTALL", "COMMENTS", "CANON_EQ") +
                listOf("UNICODE_CHARACTER_CLASS"),
        )

    /** Every option this check reports, as `RegexOption.IGNORE_CASE`. */
    val OPTIONS: Set<String> = OPTION_NAMES.flatMap { (owner, names) -> names.map { "$owner.$it" } }.toSet()

    private const val UNRESOLVED = "unresolved"

    /** Every construct this check reports, by the name findings and `exceptions.txt` use. */
    val CONSTRUCTS: Set<String> =
        ESCAPES.keys.map { "\\$it" }.toSet() +
            setOf("\\p", "escape", ".", "$", "{", "}", "(?flags)", "[:", "[[", "&&", "--", UNRESOLVED) +
            OPTIONS

    private val QUANTIFIER = Regex("[0-9]+(?:,[0-9]*)?")
    private val PATTERN_CALLS = setOf("compile", "matches")
    private val RECEIVER_CALLS = setOf("toRegex", "toPattern")
    private val REFERENCED = setOf("Regex", "compile", "toRegex", "toPattern")
    private val PATTERN_PARAMETERS = setOf("pattern", "regex")

    /** What may follow a value that is not the end of it (`.length`, `?: x`, `[0]`, `- 1`). */
    private const val CONTINUATIONS = ".?[(-*/%!<>=|&"

    /** What [check] found: how many regexes it read, what they use, and the allowances nothing needed. */
    data class Result(
        val sites: Int,
        val findings: List<RegexFinding>,
        val unused: List<RegexAllowance>,
    )

    /** Findings in [files] (path relative to the repository root → source) that [allowed] does not cover. */
    fun check(
        files: Map<String, String>,
        allowed: List<RegexAllowance>,
    ): Result {
        val tokens = files.mapValues { (_, source) -> KotlinTokens.of(source) }
        val constants = Constants(tokens.values)
        val sites = tokens.flatMap { (file, list) -> sites(file, list, constants) }
        val findings = sites.flatten() + tokens.flatMap { (file, list) -> options(file, list) }
        val used = mutableSetOf<RegexAllowance>()
        val left =
            findings.filter { finding ->
                val allowance = allowed.firstOrNull { it.file == finding.file && it.construct == finding.construct }
                allowance?.let(used::add)
                allowance == null
            }
        return Result(sites.size, left, allowed.filter { it !in used })
    }

    /** `<file> <construct>  # <reason>` per line, `#` lines and blank lines skipped; a reason is required. */
    fun parseAllowances(text: String): List<RegexAllowance> =
        text.lines().mapIndexedNotNull { index, raw ->
            if (raw.isBlank() || raw.trimStart().startsWith("#")) return@mapIndexedNotNull null
            val reason = raw.substringAfter('#', "").trim()
            val fields =
                raw
                    .substringBefore('#')
                    .trim()
                    .split(' ', '\t')
                    .filter { it.isNotEmpty() }
            require(fields.size == 2 && reason.isNotEmpty()) {
                "exceptions.txt line ${index + 1} is not `<file> <construct>  # <reason>`: '$raw'"
            }
            require(fields[1] in CONSTRUCTS) { "exceptions.txt line ${index + 1}: unknown construct '${fields[1]}'" }
            RegexAllowance(fields[0], fields[1], reason)
        }

    /**
     * Why [canary] and [listed] (`expected.txt`) no longer prove that every construct is reported,
     * `null` when they do: [listed] must be exactly [CONSTRUCTS], and [canary] must use each one.
     */
    fun canaryProblem(
        canary: String,
        listed: Set<String>,
    ): String? {
        val reported = check(mapOf("canary" to canary), emptyList()).findings.map { it.construct }.toSet()
        val unlisted = CONSTRUCTS - listed
        val unknown = listed - CONSTRUCTS
        val silent = listed - reported
        return if (unlisted.isEmpty() && unknown.isEmpty() && silent.isEmpty()) {
            null
        } else {
            "regex portability canary: not in expected.txt $unlisted, unknown $unknown, no longer reported $silent. " +
                "Every construct needs a line in expected.txt and a regex in Canary.kt that uses it."
        }
    }

    /** The constructs of [pattern] that read differently, each once, with what to write instead. */
    fun constructs(pattern: String): Map<String, String> = PatternReader(pattern).read().distinctBy { it.first }.toMap()

    /** The findings of each regex in [tokens], one list per regex. */
    private fun sites(
        file: String,
        tokens: List<KotlinToken>,
        constants: Constants,
    ): List<List<RegexFinding>> =
        tokens.indices.mapNotNull { i ->
            val operands = siteAt(tokens, i) ?: return@mapNotNull null
            val line = tokens[i].line
            when (val pattern = operands.tokens?.let(constants::resolve)) {
                null -> {
                    listOf(
                        RegexFinding(
                            file,
                            line,
                            UNRESOLVED,
                            "is a pattern this check cannot read: build it from literals and constants",
                        ),
                    )
                }

                else -> {
                    constructs(pattern).map { (construct, why) -> RegexFinding(file, line, construct, why) }
                }
            }
        }

    /** The pattern operands of a regex; [tokens] is `null` when its pattern is no `a + b + …`. */
    private class Operands(
        val tokens: List<KotlinToken>?,
    )

    /** The regex that starts at [i], `null` when none does. */
    private fun siteAt(
        tokens: List<KotlinToken>,
        i: Int,
    ): Operands? {
        val word = (tokens[i] as? Word)?.text ?: return null
        val before = tokens.getOrNull(i - 1)
        val next = tokens.getOrNull(i + 1)
        val member = (tokens.getOrNull(i + 2) as? Word)?.text
        return when {
            // A reference (`::Regex`, `Pattern::compile`) gets its pattern where this check cannot see it.
            before.isMark(':') && tokens.getOrNull(i - 2).isMark(':') && word in REFERENCED -> {
                Operands(null)
            }

            word == "Regex" && next.isMark('(') -> {
                Operands(argumentAt(tokens, i + 2))
            }

            word == "Pattern" && next.isMark('.') && member in PATTERN_CALLS && tokens.getOrNull(i + 3).isMark('(') -> {
                Operands(argumentAt(tokens, i + 4))
            }

            word in RECEIVER_CALLS && before.isMark('.') && next.isMark('(') -> {
                Operands(tokens.getOrNull(i - 2)?.takeIf { it is Text || it is Word }?.let(::listOf))
            }

            // `String.matches("…")`; `Pattern.matches(…)` is read above.
            word == "matches" && before.isMark('.') && next.isMark('(') && tokens.getOrNull(i + 2) is Text &&
                (tokens.getOrNull(i - 2) as? Word)?.text != "Pattern" -> {
                Operands(argumentAt(tokens, i + 2))
            }

            else -> {
                null
            }
        }
    }

    /** The operands of a `a + b + …` argument at [start], ending at `,` or `)`; `null` if it is anything else. */
    private fun argumentAt(
        tokens: List<KotlinToken>,
        start: Int,
    ): List<KotlinToken>? {
        var at = start
        if ((tokens.getOrNull(at) as? Word)?.text in PATTERN_PARAMETERS && tokens.getOrNull(at + 1).isMark('=')) at += 2
        val (operands, end) = concatenation(tokens, at) ?: return null
        val after = tokens.getOrNull(end)
        return operands.takeIf { after.isMark(',') || after.isMark(')') }
    }

    /** Literals and names joined by `+` from [start], and the index after them; `null` when there is none. */
    private fun concatenation(
        tokens: List<KotlinToken>,
        start: Int,
    ): Pair<List<KotlinToken>, Int>? {
        val operands = mutableListOf<KotlinToken>()
        var at = start
        while (true) {
            val (operand, next) = operand(tokens, at) ?: return null
            operands += operand
            at = next
            if (!tokens.getOrNull(at).isMark('+')) return operands to at
            at++
        }
    }

    /** A string literal, or a name (its last segment if qualified), at [at]; a call or an index is no operand. */
    private fun operand(
        tokens: List<KotlinToken>,
        at: Int,
    ): Pair<KotlinToken, Int>? {
        val first = tokens.getOrNull(at)
        if (first is Text) return first to at + 1
        if (first !is Word || !first.text.first().let { it.isLetter() || it == '_' }) return null
        var last: Word = first
        var end = at + 1
        while (tokens.getOrNull(end).isMark('.') && tokens.getOrNull(end + 1) is Word) {
            last = tokens[end + 1] as Word
            end += 2
        }
        val after = tokens.getOrNull(end)
        return if (after.isMark('(') || after.isMark('[')) null else last to end
    }

    /** The options of [OPTIONS] named anywhere in [tokens]. */
    private fun options(
        file: String,
        tokens: List<KotlinToken>,
    ): List<RegexFinding> =
        tokens.indices.mapNotNull { i ->
            val option = "${(tokens[i] as? Word)?.text}.${(tokens.getOrNull(i + 2) as? Word)?.text}"
            if (tokens.getOrNull(i + 1).isMark('.') && option in OPTIONS) {
                RegexFinding(file, tokens[i].line, option, "reads case or lines differently on Android: do without it")
            } else {
                null
            }
        }

    private fun KotlinToken?.isMark(c: Char): Boolean = this is Mark && char == c

    /**
     * String constants of all files by simple name: `val NAME [: Type] = <literals and names joined by +>`.
     * A name declared with different values, or one whose value refers back to itself, does not resolve.
     */
    private class Constants(
        files: Collection<List<KotlinToken>>,
    ) {
        private val declared: Map<String, List<List<KotlinToken>>> =
            files
                .flatMap { tokens -> tokens.indices.mapNotNull { i -> declaration(tokens, i) } }
                .groupBy({ it.first }, { it.second })

        fun resolve(operands: List<KotlinToken>): String? = resolve(operands, emptySet())

        private fun resolve(
            operands: List<KotlinToken>,
            seen: Set<String>,
        ): String? {
            val out = StringBuilder()
            for (operand in operands) out.append(value(operand, seen) ?: return null)
            return out.toString()
        }

        private fun value(
            operand: KotlinToken,
            seen: Set<String>,
        ): String? =
            when (operand) {
                is Text -> text(operand.parts, seen)
                is Word -> named(operand.text, seen)
                is Mark -> null
            }

        private fun text(
            parts: List<TextPart>,
            seen: Set<String>,
        ): String? {
            val out = StringBuilder()
            for (part in parts) {
                when (part) {
                    is TextPart.Chars -> out.append(part.text)
                    is TextPart.Template -> out.append(template(part.tokens, seen) ?: return null)
                }
            }
            return out.toString()
        }

        private fun template(
            tokens: List<KotlinToken>,
            seen: Set<String>,
        ): String? {
            val (operands, end) = concatenation(tokens, 0) ?: return null
            return if (end == tokens.size) resolve(operands, seen) else null
        }

        private fun named(
            name: String,
            seen: Set<String>,
        ): String? {
            if (name in seen) return null
            return declared[name]
                .orEmpty()
                .map { resolve(it, seen + name) }
                .distinct()
                .singleOrNull()
        }

        /** `val NAME [: Type] = operands` at [i], as the name and its operands. */
        private fun declaration(
            tokens: List<KotlinToken>,
            i: Int,
        ): Pair<String, List<KotlinToken>>? {
            if ((tokens[i] as? Word)?.text != "val") return null
            val name = (tokens.getOrNull(i + 1) as? Word)?.text ?: return null
            var at = i + 2
            if (tokens.getOrNull(at).isMark(':') && tokens.getOrNull(at + 1) is Word) at += 2
            if (!tokens.getOrNull(at).isMark('=')) return null
            val (operands, end) = concatenation(tokens, at + 1) ?: return null
            val after = tokens.getOrNull(end)
            return if (after is Mark && after.char in CONTINUATIONS) null else name to operands
        }
    }

    /**
     * Reads a java.util.regex pattern far enough to see its constructs: escapes, classes, groups and
     * quantifiers. It does not validate the pattern; the JVM tests compile every one.
     */
    private class PatternReader(
        private val p: String,
    ) {
        private var at = 0
        private val found = mutableListOf<Pair<String, String>>()

        fun read(): List<Pair<String, String>> {
            while (at < p.length) {
                when (p[at]) {
                    '\\' -> escape()
                    '[' -> set()
                    '(' -> group()
                    '{' -> quantifier()
                    else -> plain(p[at++])
                }
            }
            return found
        }

        private fun report(
            construct: String,
            why: String,
        ) {
            found += construct to why
        }

        private fun plain(c: Char) {
            when (c) {
                '.' -> {
                    report(".", "leaves out a set of line terminators that differs: write the class out")
                }

                '$' -> {
                    report(
                        "$",
                        "ends before a final line terminator, a set that differs: write \\z or use matchEntire",
                    )
                }

                '}' -> {
                    report("}", "is a syntax error on Android: write \\}")
                }
            }
        }

        /** `{n}`, `{n,}` or `{n,m}`; any other `{` is reported. */
        private fun quantifier() {
            val end = p.indexOf('}', at)
            if (end > at && QUANTIFIER.matches(p.substring(at + 1, end))) {
                at = end + 1
            } else {
                report("{", "is no quantifier, which the engines read differently: write \\{")
                at++
            }
        }

        /** `(?:`, lookarounds, atomic and named groups read alike; inline flags and comments do not. */
        private fun group() {
            at++
            if (p.getOrNull(at) != '?') return
            val kind = p.getOrNull(at + 1)
            if (kind == null || kind !in ":=!><") {
                report("(?flags)", "sets flags or a comment, which fold or read lines differently: do without them")
            }
            at++
        }

        private fun escape() {
            val code = p.getOrNull(at + 1)
            at += 2
            when {
                code == null -> {
                    report("escape", "is a trailing backslash")
                }

                code in ESCAPES -> {
                    report("\\$code", ESCAPES.getValue(code))
                }

                code == 'p' || code == 'P' -> {
                    property()
                }

                code == 'Q' -> {
                    at = p.indexOf("\\E", at).let { if (it < 0) p.length else it + 2 }
                }

                code == 'x' && p.getOrNull(at) == '{' -> {
                    at =
                        p.indexOf('}', at).let { if (it < 0) p.length else it + 1 }
                }

                code == 'x' -> {
                    at = minOf(p.length, at + 2)
                }

                code == 'u' -> {
                    at = minOf(p.length, at + 4)
                }

                code == 'k' -> {
                    at = p.indexOf('>', at).let { if (it < 0) p.length else it + 1 }
                }

                code in SAME_ESCAPES || !code.isLetter() -> {
                    Unit
                }

                else -> {
                    report("escape", "\\$code is an escape the engines may read differently")
                }
            }
        }

        /** `\p{Category}`: a general category reads alike; scripts, blocks, binary and POSIX properties do not. */
        private fun property() {
            val end = p.indexOf('}', at)
            val name = if (p.getOrNull(at) == '{' && end > at) p.substring(at + 1, end) else null
            if (name !in CATEGORIES) {
                report("\\p", "is a property other than a general category, which differs: write the class out")
            }
            at = if (name == null) at + 1 else end + 1
        }

        /** A `[…]` class: nested classes, intersections, subtractions, POSIX names and braces read differently. */
        private fun set() {
            if (p.startsWith("[:", at)) report("[:", "is a POSIX class on Android: write the class out")
            at++
            while (at < p.length && p[at] != ']') {
                if (p[at] == '\\') {
                    escape()
                    continue
                }
                when {
                    p.startsWith("[:", at) -> report("[:", "is a POSIX class on Android: write the class out")
                    p[at] == '[' -> report("[[", "is a nested class: a union on the JVM, a set expression on Android")
                    p.startsWith("&&", at) -> report("&&", "is an intersection the engines read differently")
                    p.startsWith("--", at) -> report("--", "is a subtraction on Android and a range on the JVM")
                    p[at] == '{' -> report("{", "starts a string in an Android class: write \\{")
                    p[at] == '}' -> report("}", "ends a string in an Android class: write \\}")
                }
                at++
            }
            at++
        }
    }
}
