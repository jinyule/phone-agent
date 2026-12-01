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
 * Every `Regex(…)`, `toRegex()`, `toPattern()`, `Pattern.compile(…)`, `Pattern.matches(…)`,
 * `String.matches("…")` and pattern argument of a `Scanner` ([SCANNER_CALLS],
 * [SCANNER_STRING_CALLS]), also one in the code of a string template, and one of these but
 * `String.matches` on an implicit receiver too (`with(scanner) { next(p) }`, `with(p) { toRegex() }`),
 * must have a pattern made of string literals and string constants:
 * `const val`s of literals, templates and `+` declared outside functions, which the regex sees by
 * name in its file, its package or what it imports, or qualified by their object ([Scope]), and
 * such `val`s of its own file; a `val` of another file that is no `const val` does not resolve. A
 * name the file also binds as a parameter, a local, or a lambda, loop or catch variable does not
 * resolve, nor does a `var`, an overridable `val` or one with any other value. Options must be
 * named as such (`RegexOption.X`, `setOf(…)`, `Pattern.X or …`). A reference to one of these calls
 * but `String.matches` (`::Regex`, `scanner::next`, `Pattern::matches`) is unresolved. The
 * constructs of [CONSTRUCTS] in a pattern are reported; so is a pattern or options that cannot be
 * read (`unresolved`), any of [OPTIONS] named anywhere, and a `typealias` or an import under which
 * a regex goes by a name this check does not know. A construct a file really needs is listed in
 * `exceptions.txt` with its reason; an entry nothing needs fails too, so the list cannot go stale.
 *
 * Not read, so a regex there is not checked: `Scanner.findAll(…)`, a name `Regex.findAll(input)`
 * has too; `FileSystem.getPathMatcher("regex:…")`; `matches(p)` of a `java.lang.String` on an
 * implicit receiver (`with(s) { matches(p) }`) and a reference to it (`::matches`, `s::matches`,
 * `java.lang.String::matches`), which Kotlin's own String has not, so only code that names
 * `java.lang.String` as a type has them; and a call with no receiver written whose name the file
 * also declares a `fun` by and whose pattern cannot be read, which may be that `fun`'s and is not
 * reported `unresolved`: `with(scanner) { next(p) }` next to a `fun next(…)`, or
 * `override fun next() = next(p)` of an Iterator over a Scanner, with `p` a parameter. Such a
 * call is checked as any other when its pattern can be read. A `fun` declared in the code of a
 * string template is none the file declares: a call by its name is read as any other, and reported
 * `unresolved` when its pattern cannot be, as `next(input)` is in
 * `"${run { fun next(s: String): String { return s }; next(input) }}"`.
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
    private const val TYPEALIAS = "typealias"
    private const val IMPORT = "import"

    /** Every construct this check reports, by the name findings and `exceptions.txt` use. */
    val CONSTRUCTS: Set<String> =
        ESCAPES.keys.map { "\\$it" }.toSet() +
            setOf("\\p", "escape", ".", "$", "{", "}", "(?flags)", "[:", "[[", "&&", "--", UNRESOLVED) +
            setOf(TYPEALIAS, IMPORT) +
            OPTIONS

    private val QUANTIFIER = Regex("[0-9]+(?:,[0-9]*)?")
    private val PATTERN_CALLS = setOf("compile", "matches")
    private val RECEIVER_CALLS = setOf("toRegex", "toPattern")
    private val PATTERN_PARAMETERS = setOf("pattern", "regex")
    private val OPTION_PARAMETERS = setOf("option", "options", "flags")
    private const val REGEX_OPTION = "RegexOption"
    private const val PATTERN = "Pattern"

    /** Scanner calls whose first argument is a pattern. */
    private val SCANNER_CALLS = setOf("useDelimiter", "findInLine", "findWithinHorizon")

    /** Scanner calls with a pattern as their one argument, whose names other methods have too ([scannerCall]). */
    private val SCANNER_STRING_CALLS = setOf("hasNext", "next", "skip")

    /** Calls a reference to which (`::Regex`, `scanner::next`) is unresolved: it gets its pattern out of sight. */
    private val REFERENCED = setOf("Regex", "compile") + RECEIVER_CALLS + SCANNER_CALLS + SCANNER_STRING_CALLS

    /** Types that make or configure a regex: a `typealias` of one is reported. */
    private val REGEX_TYPES = setOf("Regex", PATTERN, REGEX_OPTION, "Scanner")

    /** The names this check finds regexes by: an import that renames one is reported. */
    private val SITE_NAMES = REGEX_TYPES + PATTERN_CALLS + RECEIVER_CALLS + SCANNER_CALLS + SCANNER_STRING_CALLS

    /** Words before a name followed by `:` that declare it rather than bind it ([Source.bound]). */
    private val DECLARING = setOf("val", "var", "class", "object", "interface")

    private val MODIFIERS =
        setOf("private", "internal", "public", "protected", "const", "final") +
            setOf("open", "override", "abstract", "lateinit", "expect", "actual", "external")

    /** Modifiers of a `val` whose value may come from elsewhere. */
    private val OVERRIDABLE = setOf("open", "override", "abstract", "lateinit", "expect", "actual", "external")

    /** Keywords that open a block other than a class body ([Source.body]). */
    private val STATEMENTS =
        setOf("fun", "init", "get", "set", "constructor", "if", "else", "when", "try", "catch", "finally") +
            setOf("for", "while", "do", "return", "throw", "by", "val", "var")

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
        val sources = files.map { (file, text) -> Source(file, KotlinTokens.of(text)) }
        val scope = Scope(sources)
        val sites = sources.flatMap { sites(it, scope) }
        val findings = sites.flatten() + sources.flatMap { options(it) + renames(it) }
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
     * Why [canary] and [listed] (`expected.txt`) no longer prove that every construct and every way
     * of writing a regex is reported, `null` when they do: [listed] must be exactly [CONSTRUCTS],
     * [canary] must use each one, and each line of [canary] with code on it must report something,
     * but its `package` line and imports that hide nothing. [support] is another file [canary] may
     * import from; what it reports does not count.
     */
    fun canaryProblem(
        canary: String,
        listed: Set<String>,
        support: String = "",
    ): String? {
        val findings =
            check(mapOf("canary" to canary, "support" to support), emptyList()).findings.filter {
                it.file ==
                    "canary"
            }
        val reported = findings.map { it.construct }.toSet()
        val unlisted = CONSTRUCTS - listed
        val unknown = listed - CONSTRUCTS
        val silent = listed - reported
        val quiet = (codeLines(canary) - findings.map { it.line }.toSet()).sorted()
        return if (unlisted.isEmpty() && unknown.isEmpty() && silent.isEmpty() && quiet.isEmpty()) {
            null
        } else {
            "regex portability canary: not in expected.txt $unlisted, unknown $unknown, no longer reported $silent, " +
                "lines that report nothing $quiet. Every construct needs a line in expected.txt and a regex in " +
                "Canary.kt that uses it; every line of Canary.kt but its package and plain imports must report one."
        }
    }

    /** The lines of [canary] with code on them, but its `package` line and imports that hide nothing. */
    private fun codeLines(canary: String): Set<Int> {
        val source = Source("canary", KotlinTokens.of(canary))
        val plain = source.imports.filterNot { it.hides() }.map { it.line } + listOfNotNull(source.pkgLine)
        return source.tokens.map { it.line }.toSet() - plain.toSet()
    }

    /** The constructs of [pattern] that read differently, each once, with what to write instead. */
    fun constructs(pattern: String): Map<String, String> = PatternReader(pattern).read().distinctBy { it.first }.toMap()

    /** The findings of each regex in [source], the code of its templates included ([positions]), one list per regex. */
    private fun sites(
        source: Source,
        scope: Scope,
    ): List<List<RegexFinding>> =
        positions(source.tokens).toList().mapNotNull { (tokens, i) ->
            val operands = siteAt(tokens, i, source.functions) ?: return@mapNotNull null
            val line = tokens[i].line
            when (val pattern = operands.parts?.let { scope.resolve(it, source) }) {
                null -> {
                    if (operands.quiet) return@mapNotNull emptyList()
                    listOf(
                        RegexFinding(
                            source.file,
                            line,
                            UNRESOLVED,
                            "is a pattern or options this check cannot read: build the pattern from literals and " +
                                "constants declared outside functions, and name options as RegexOption.X or Pattern.X",
                        ),
                    )
                }

                else -> {
                    constructs(pattern).map { (construct, why) -> RegexFinding(source.file, line, construct, why) }
                }
            }
        }

    /**
     * Every position in [tokens] in source order, a string's followed by those of the code in its
     * templates (`"${Regex("…")}"`), recursively: the tokens it is in, and its index there.
     */
    private fun positions(tokens: List<KotlinToken>): Sequence<Pair<List<KotlinToken>, Int>> =
        tokens.indices.asSequence().flatMap { i -> sequenceOf(tokens to i) + templates(tokens[i]).flatMap(::positions) }

    /** The code of each template of [token] when it is a string, not of the templates in that code. */
    private fun templates(token: KotlinToken): Sequence<List<KotlinToken>> =
        (token as? Text)
            ?.parts
            .orEmpty()
            .asSequence()
            .filterIsInstance<TextPart.Template>()
            .map { it.tokens }

    /** A part of a pattern: a string literal, or a name as written (`NAME`, `Words.NAME`). */
    private sealed interface Operand

    private class Literal(
        val text: Text,
    ) : Operand

    private class Name(
        val path: List<String>,
    ) : Operand

    /**
     * The pattern operands of a regex; [parts] is `null` when its pattern or options cannot be read,
     * which is no finding when it is [quiet]: a call that may be a `fun` of its file ([siteAt]).
     */
    private class Operands(
        val parts: List<Operand>?,
        val quiet: Boolean = false,
    )

    /**
     * The regex that starts at [i] of [tokens], `null` when none does. A call with no receiver
     * written of one of [functions], the names its file declares a `fun` by, may be that `fun`'s:
     * its pattern is checked when it can be read, and is no finding when it cannot.
     */
    private fun siteAt(
        tokens: List<KotlinToken>,
        i: Int,
        functions: Set<String>,
    ): Operands? {
        val word = tokens.word(i) ?: return null
        val before = tokens.getOrNull(i - 1)
        val next = tokens.getOrNull(i + 1)
        val member = tokens.word(i + 2)
        val call = next.isMark('(') && !declared(tokens, i)
        val called = call && before.isMark('.')
        // `::`, not an elvis's `?:`, before the name.
        val reference = before.isMark(':') && tokens.getOrNull(i - 2).isMark(':')
        // No receiver written: an extension's own, or a scope function's (`with(scanner) { next(SEP) }`).
        val bare = call && !before.isMark('.') && !reference
        val quiet = word in functions
        return when {
            // A reference (`::Regex`, `Pattern::compile`, `scanner::next`).
            reference && word in REFERENCED -> {
                Operands(null)
            }

            // `Pattern::matches`; `Regex::matches` takes no pattern.
            reference && word == "matches" && tokens.word(i - 3) == PATTERN -> {
                Operands(null)
            }

            word == "Regex" && next.isMark('(') -> {
                call(tokens, i + 2, REGEX_OPTION)
            }

            word == "Pattern" && next.isMark('.') && member in PATTERN_CALLS && tokens.getOrNull(i + 3).isMark('(') -> {
                call(tokens, i + 4, PATTERN.takeIf { member == "compile" })
            }

            word in RECEIVER_CALLS && called -> {
                val receiver = receiver(tokens, i - 2)
                Operands(
                    receiver?.takeIf {
                        optionsAt(
                            tokens,
                            i + 2,
                            if (word ==
                                "toRegex"
                            ) {
                                REGEX_OPTION
                            } else {
                                PATTERN
                            },
                        )
                    },
                )
            }

            // `String.matches("…")`; `Pattern.matches(…)` is read above.
            word == "matches" && called && tokens.getOrNull(i + 2) is Text && tokens.word(i - 2) != "Pattern" -> {
                Operands(argument(tokens, i + 2)?.first)
            }

            word in SCANNER_CALLS && called -> {
                Operands(argument(tokens, i + 2)?.first)
            }

            word in SCANNER_STRING_CALLS && called -> {
                scannerCall(tokens, i)
            }

            // `with(pattern) { toRegex() }`: the receiver cannot be seen.
            word in RECEIVER_CALLS && bare -> {
                Operands(null, quiet)
            }

            word in SCANNER_CALLS && bare -> {
                Operands(argument(tokens, i + 2)?.first, quiet)
            }

            word in SCANNER_STRING_CALLS && bare -> {
                scannerCall(tokens, i)?.let { Operands(it.parts, quiet) }
            }

            else -> {
                null
            }
        }
    }

    /** A call's pattern argument at [start]; options after it must be [owner]'s, named as such ([optionsAt]). */
    private fun call(
        tokens: List<KotlinToken>,
        start: Int,
        owner: String?,
    ): Operands {
        val (operands, end) = argument(tokens, start) ?: return Operands(null)
        val readable = owner == null || tokens.mark(end, ')') || optionsAt(tokens, end + 1, owner)
        return Operands(operands.takeIf { readable })
    }

    /**
     * `hasNext(…)`, `next(…)` or `skip(…)` at [i]: a Scanner's pattern, whatever the receiver is,
     * also an implicit one, unless the call cannot be a Scanner's: no argument, a number alone
     * ([numberAt]: `skip(1)`), more than one (`skip(a, b)`) or a trailing lambda (`next(key) { … }`).
     * Its pattern is unresolved when it cannot be read, as one a number only starts cannot
     * (`next(0.toString() + p)`, `skip(1 + n)`).
     */
    private fun scannerCall(
        tokens: List<KotlinToken>,
        i: Int,
    ): Operands? {
        if (tokens.mark(i + 2, ')') || numberAt(tokens, i + 2)) return null
        val parsed = argument(tokens, i + 2)
        val end = parsed?.second
        val more = end != null && tokens.mark(end, ',') && !tokens.mark(end + 1, ')')
        val lambda = end != null && tokens.mark(end, ')') && tokens.mark(end + 1, '{')
        return if (more || lambda) null else Operands(parsed?.first)
    }

    /**
     * Whether the argument at [start] is a number and nothing else, the first of several included: a
     * word that starts with a digit (`1`, `1L`, `0x10`, `1_000`), possibly with a fraction (`1.5`),
     * then `,` or `)`. A sign (`-1`, `1e-3`), anything after the number (`0.toString()`, `1 + n`) or
     * a name in backticks (`` `1` ``, `` 1.`2` ``) makes it no number.
     */
    private fun numberAt(
        tokens: List<KotlinToken>,
        start: Int,
    ): Boolean {
        if (!tokens.digitAt(start)) return false
        val end = if (tokens.mark(start + 1, '.') && tokens.digitAt(start + 2)) start + 3 else start + 1
        return tokens.mark(end, ',') || tokens.mark(end, ')')
    }

    /**
     * Whether a word that starts with a digit is at [at], not one in backticks (a name): a number,
     * or the fraction of one.
     */
    private fun List<KotlinToken>.digitAt(at: Int): Boolean =
        (getOrNull(at) as? Word)
            ?.takeUnless { it.backticked }
            ?.text
            ?.first()
            ?.isDigit() == true

    /**
     * Whether the name at [i] is one a `fun` declares (`fun next(`, `fun Scanner.next(`), not a call.
     * One with type parameters (`fun <T> next(`), a nullable receiver (`fun Scanner?.skip(`) or a
     * receiver with type arguments (`fun List<String>.next(`) is not seen, so it is read as a call:
     * reported, never missed.
     */
    private fun declared(
        tokens: List<KotlinToken>,
        i: Int,
    ): Boolean {
        var at = i - 1
        while (tokens.mark(at, '.') && tokens.word(at - 1) != null) at -= 2
        return tokens.word(at) == "fun"
    }

    /** The operands of a `a + b + …` argument at [start] and the `,` or `)` after it; `null` if it is anything else. */
    private fun argument(
        tokens: List<KotlinToken>,
        start: Int,
    ): Pair<List<Operand>, Int>? {
        var at = start
        if (tokens.word(at) in PATTERN_PARAMETERS && tokens.mark(at + 1, '=')) at += 2
        val (operands, end) = concatenation(tokens, at) ?: return null
        return (operands to end).takeIf { tokens.mark(end, ',') || tokens.mark(end, ')') }
    }

    /**
     * Whether options of [owner] named as such start at [start] and end the call: `RegexOption.X` or
     * `setOf(RegexOption.X, …)` for a [Regex], `Pattern.X or Pattern.Y` for a [java.util.regex.Pattern],
     * each name possibly qualified; or none (a `)`, also after a trailing comma).
     */
    private fun optionsAt(
        tokens: List<KotlinToken>,
        start: Int,
        owner: String,
    ): Boolean {
        var at = start
        if (tokens.mark(at, ')')) return true
        if (tokens.word(at) in OPTION_PARAMETERS && tokens.mark(at + 1, '=')) at += 2
        val set = owner == REGEX_OPTION && tokens.word(at) == "setOf" && tokens.mark(at + 1, '(')
        if (set) at += 2
        while (true) {
            at = optionAt(tokens, at, owner) ?: return false
            val more = if (set) tokens.mark(at, ',') && !tokens.mark(at + 1, ')') else tokens.word(at) == "or"
            if (!more) break
            at++
        }
        if (set) {
            if (tokens.mark(at, ',')) at++
            if (!tokens.mark(at, ')')) return false
            at++
        }
        if (tokens.mark(at, ',')) at++
        return tokens.mark(at, ')')
    }

    /** An option of [owner] at [at] (`Pattern.X`, also qualified), and the index after it; `null` when there is none. */
    private fun optionAt(
        tokens: List<KotlinToken>,
        at: Int,
        owner: String,
    ): Int? {
        var segment = at
        while (tokens.word(segment) != null && tokens.mark(segment + 1, '.')) {
            if (tokens.word(segment) == owner) return (segment + 3).takeIf { tokens.word(segment + 2) != null }
            segment += 2
        }
        return null
    }

    /** The receiver of a call that ends at [end]: a string literal or a name (`NAME`, `Words.NAME`), else `null`. */
    private fun receiver(
        tokens: List<KotlinToken>,
        end: Int,
    ): List<Operand>? {
        val last = tokens.getOrNull(end)
        if (last is Text) return listOf<Operand>(Literal(last)).takeUnless { tokens.mark(end - 1, '.') }
        val path = mutableListOf<String>()
        var at = end
        while (true) {
            path.add(0, tokens.word(at) ?: return null)
            if (!tokens.mark(at - 1, '.')) break
            at -= 2
        }
        return listOf<Operand>(Name(path)).takeIf { path.first().first().let { it.isLetter() || it == '_' } }
    }

    /** Literals and names joined by `+` from [start], and the index after them; `null` when there is none. */
    private fun concatenation(
        tokens: List<KotlinToken>,
        start: Int,
    ): Pair<List<Operand>, Int>? {
        val operands = mutableListOf<Operand>()
        var at = start
        while (true) {
            val (operand, next) = operand(tokens, at) ?: return null
            operands += operand
            at = next
            if (!tokens.mark(at, '+')) return operands to at
            at++
        }
    }

    /** A string literal, or a name as written (`NAME`, `Words.NAME`), at [at]; a call or an index is no operand. */
    private fun operand(
        tokens: List<KotlinToken>,
        at: Int,
    ): Pair<Operand, Int>? {
        val first = tokens.getOrNull(at)
        if (first is Text) return Literal(first) to at + 1
        if (first !is Word || !first.text.first().let { it.isLetter() || it == '_' }) return null
        val path = mutableListOf(first.text)
        var end = at + 1
        while (tokens.mark(end, '.')) {
            path += tokens.word(end + 1) ?: break
            end += 2
        }
        return if (tokens.mark(end, '(') || tokens.mark(end, '[')) null else Name(path) to end
    }

    /** The options of [OPTIONS] named anywhere in [source], the code of its templates included. */
    private fun options(source: Source): List<RegexFinding> =
        positions(source.tokens).toList().mapNotNull { (tokens, i) ->
            val option = "${tokens.word(i)}.${tokens.word(i + 2)}"
            if (tokens.mark(i + 1, '.') && option in OPTIONS) {
                RegexFinding(
                    source.file,
                    tokens[i].line,
                    option,
                    "reads case or lines differently on Android: do without it",
                )
            } else {
                null
            }
        }

    /**
     * A `typealias` of a type of [REGEX_TYPES], and an import that renames a name this check finds
     * regexes by or brings in Pattern's factories ([Import.hides]): under those names, no regex is found.
     */
    private fun renames(source: Source): List<RegexFinding> {
        val tokens = source.tokens
        val aliases =
            tokens.indices.mapNotNull { i ->
                if (tokens.word(i) != "typealias") return@mapNotNull null
                var at = i + 1
                while (at < tokens.size && !tokens.mark(at, '=')) at++
                var type: String? = null
                at++
                while (true) {
                    type = tokens.word(at) ?: break
                    if (!tokens.mark(at + 1, '.')) break
                    at += 2
                }
                RegexFinding(source.file, tokens[i].line, TYPEALIAS, "gives $type another name: write $type")
                    .takeIf { type in REGEX_TYPES }
            }
        val imports =
            source.imports.filter { it.hides() }.map {
                RegexFinding(
                    source.file,
                    it.line,
                    IMPORT,
                    "renames ${it.path.last()} or imports Pattern's factories: import the class as it is",
                )
            }
        return aliases + imports
    }

    private fun KotlinToken?.isMark(c: Char): Boolean = this is Mark && char == c

    private fun List<KotlinToken>.mark(
        at: Int,
        c: Char,
    ): Boolean = getOrNull(at).isMark(c)

    private fun List<KotlinToken>.word(at: Int): String? = (getOrNull(at) as? Word)?.text

    /** `import a.b.C`, `import a.b.*` ([star]) or `import a.b.C as D` ([alias]), on [line]. */
    private class Import(
        val path: List<String>,
        val star: Boolean,
        val alias: String?,
        val line: Int,
    ) {
        /** Whether a regex made through this import goes by a name this check does not know. */
        fun hides(): Boolean =
            (alias != null && path.last() in SITE_NAMES) ||
                (star && path.last() == "Pattern") ||
                (!star && path.size > 1 && path[path.size - 2] == "Pattern" && path.last() in PATTERN_CALLS)
    }

    /**
     * A `val` or `var` named [name] outside any function, in the class or object [container] (`null`:
     * the top level; `""`: an anonymous object; a companion's is its class's). [operands] are its value
     * when that is literals and names joined by `+` and nothing may change it; `null` otherwise
     * (a `var`, an `open`, `override` or `abstract` one, a getter, also one after a value, a delegate,
     * any other expression).
     * Only a [constant] one resolves in another file.
     */
    private class Declaration(
        val name: String,
        val container: String?,
        val source: Source,
        val operands: List<Operand>?,
        val constant: Boolean,
    )

    /** An open `(`, or an open `{` with the class or object it is the body of ([Declaration.container]). */
    private class Opening(
        val paren: Boolean,
        val container: String?,
        val keyword: String? = null,
    )

    /**
     * A file as names resolve in it ([Scope]): its package and imports, its declarations outside
     * functions, and every name it binds otherwise ([bound]: parameters, local variables, lambda,
     * loop and catch variables, destructured names), which may hide a constant of the same name.
     * Over-approximated: a name bound anywhere in the file does not resolve anywhere in it.
     */
    private class Source(
        val file: String,
        val tokens: List<KotlinToken>,
    ) {
        var pkg: String = ""
            private set
        var pkgLine: Int? = null
            private set
        val imports = mutableListOf<Import>()
        val declarations = mutableListOf<Declaration>()
        val bound = mutableSetOf<String>()

        /** The names this file declares a `fun` by ([declared]); one declared in a template's code is not seen. */
        val functions: Set<String> =
            tokens.indices
                .filter { tokens.mark(it + 1, '(') && declared(tokens, it) }
                .mapNotNull { tokens.word(it) }
                .toSet()

        init {
            Reader(tokens, ArrayDeque()).read()
            // The code of a template is an expression: what it declares is local, and it holds no package or import.
            positions(tokens)
                .flatMap { (code, i) -> templates(code[i]) }
                .forEach { Reader(it, ArrayDeque(listOf(Opening(paren = false, container = null)))).read() }
        }

        /** Reads [tokens], code inside the parentheses and braces of [open]. */
        private inner class Reader(
            private val tokens: List<KotlinToken>,
            private val open: ArrayDeque<Opening>,
        ) {
            fun read() {
                for (i in tokens.indices) read(i)
            }

            private fun read(i: Int) {
                val token = tokens[i]
                val word = tokens.word(i)
                when {
                    token.isMark('(') -> {
                        open.addLast(Opening(paren = true, container = null))
                    }

                    token.isMark('{') -> {
                        val body = body(i)
                        open.addLast(body)
                        if (body.keyword != "when") lambdaParameters(i)
                    }

                    token.isMark(')') || token.isMark('}') -> {
                        open.removeLastOrNull()
                    }

                    word == "package" && open.isEmpty() -> {
                        pkg = path(i + 1).first.joinToString(".")
                        pkgLine = token.line
                    }

                    word == "import" && open.isEmpty() -> {
                        val (path, end) = path(i + 1)
                        val star = tokens.mark(end, '.') && tokens.mark(end + 1, '*')
                        val alias = tokens.word(end + 1).takeIf { tokens.word(end) == "as" }
                        imports += Import(path, star, alias, token.line)
                    }

                    word == "val" || word == "var" -> {
                        variable(i)
                    }

                    word == "for" && tokens.mark(i + 1, '(') -> {
                        bindUntil(i + 2) { tokens.word(it) == "in" }
                    }

                    word == "set" && tokens.mark(i + 1, '(') && tokens.mark(i + 3, ')') -> {
                        tokens.word(i + 2)?.let(bound::add)
                    }

                    word != null && tokens.mark(i + 1, ':') && !tokens.mark(i + 2, ':') && !tokens.mark(i - 1, '.') &&
                        tokens.word(i - 1) !in DECLARING -> {
                        bound += word
                    }
                }
            }

            /** `a.b.c` from [start]: its words, and the index after them. */
            private fun path(start: Int): Pair<List<String>, Int> {
                val words = mutableListOf<String>()
                var at = start
                while (true) {
                    words += tokens.word(at) ?: break
                    at++
                    if (!tokens.mark(at, '.') || tokens.word(at + 1) == null) break
                    at++
                }
                return words to at
            }

            /** `val`/`var` at [i]: a declaration outside functions ([Declaration]), else names it binds. */
            private fun variable(i: Int) {
                if (tokens.mark(i + 1, '(')) {
                    var depth = 0
                    bindUntil(i + 1) {
                        if (tokens.mark(it, '(')) depth++
                        if (tokens.mark(it, ')')) depth--
                        depth == 0
                    }
                    return
                }
                val (path, end) = path(i + 1)
                val name = path.lastOrNull() ?: return
                if (open.any { it.paren || it.container == null }) {
                    bound += name
                    return
                }
                val modifiers = modifiers(i)
                val fixed = tokens.word(i) == "val" && path.size == 1 && modifiers.none { it in OVERRIDABLE }
                declarations +=
                    Declaration(
                        name,
                        open.lastOrNull()?.container,
                        this@Source,
                        value(end).takeIf { fixed },
                        "const" in modifiers,
                    )
            }

            /** The modifiers before the `val` or `var` at [i]. */
            private fun modifiers(i: Int): List<String?> =
                generateSequence(i - 1) { it - 1 }
                    .takeWhile { tokens.word(it) in MODIFIERS }
                    .map { tokens.word(it) }
                    .toList()

            /**
             * `[: Type] = <literals and names joined by +>` at [at], as those operands; `null` if it is
             * anything else, or a getter with a body follows ([getterAt]), which may return anything.
             */
            private fun value(at: Int): List<Operand>? {
                var start = at
                if (tokens.mark(start, ':') && tokens.word(start + 1) != null) start += 2
                if (!tokens.mark(start, '=')) return null
                val (operands, end) = concatenation(tokens, start + 1) ?: return null
                val after = tokens.getOrNull(end)
                return if ((after is Mark && after.char in CONTINUATIONS) || getterAt(end)) null else operands
            }

            /**
             * Whether a getter with a body (`get() = …`, `get() { … }`) starts at [at], the end of a
             * property's value: after a `;`, modifiers and annotations, as the next line may write it.
             */
            private fun getterAt(at: Int): Boolean {
                var i = if (tokens.mark(at, ';')) at + 1 else at
                while (true) {
                    i =
                        when {
                            tokens.word(i) in MODIFIERS -> i + 1
                            tokens.mark(i, '@') -> annotationEnd(i)
                            else -> return tokens.word(i) == "get" && tokens.mark(i + 1, '(')
                        }
                }
            }

            /**
             * The index after the annotation whose `@` is at [at]: `@A`, `@a.B`, with its arguments, or the
             * annotations in brackets (`@[A B]`). One with a use-site target (`@get:A`) ends at its `:`,
             * where no getter starts; code that compiles has it before a property, never before a getter.
             */
            private fun annotationEnd(at: Int): Int {
                var i = at + 1
                while (tokens.word(i) != null && tokens.mark(i + 1, '.')) i += 2
                return if (tokens.mark(i, '[')) after(i, '[', ']') else after(i + 1, '(', ')')
            }

            /** The index after the [open] at [at] and its matching [close]; [at] when no [open] is there. */
            private fun after(
                at: Int,
                open: Char,
                close: Char,
            ): Int {
                var i = at
                var depth = 0
                while (i < tokens.size && (depth > 0 || tokens.mark(i, open))) {
                    if (tokens.mark(i, open)) depth++
                    if (tokens.mark(i, close)) depth--
                    i++
                }
                return i
            }

            /**
             * What the `{` at [brace] opens: the body of a class, interface or object, by the nearest keyword
             * before it outside parentheses; any other block or lambda has no [Opening.container].
             */
            private fun body(brace: Int): Opening {
                var at = brace - 1
                var depth = 0
                while (at >= 0) {
                    val token = tokens[at]
                    val word = tokens.word(at)
                    // Inside parentheses, and a supertype or `::class` after a colon, say nothing of the block.
                    val counts = depth == 0 && !token.isMark(')') && !token.isMark('(') && !tokens.mark(at - 1, ':')
                    if (token.isMark(')')) depth++
                    if (token.isMark('(')) {
                        if (depth == 0) return Opening(paren = false, container = null)
                        depth--
                    }
                    if (counts) {
                        when {
                            token is Mark && token.char in "{};=" -> {
                                return Opening(paren = false, container = null)
                            }

                            word == "class" || word == "interface" -> {
                                return Opening(paren = false, container = tokens.word(at + 1) ?: "")
                            }

                            word == "object" -> {
                                val companion = tokens.word(at - 1) == "companion"
                                val name = if (companion) open.lastOrNull()?.container else tokens.word(at + 1)
                                return Opening(paren = false, container = name ?: "")
                            }

                            word in STATEMENTS -> {
                                return Opening(paren = false, container = null, keyword = word)
                            }
                        }
                    }
                    at--
                }
                return Opening(paren = false, container = null)
            }

            /** `{ a, b -> …}`, `{ (a, b): T -> …}`: the names before the arrow of the lambda that opens at [brace]. */
            private fun lambdaParameters(brace: Int) {
                var at = brace + 1
                while (tokens.word(at) != null || tokens.getOrNull(at).let { it is Mark && it.char in ",:()<>?." }) at++
                if (tokens.mark(at, '-') && tokens.mark(at + 1, '>')) {
                    (brace + 1 until at).mapNotNull { tokens.word(it) }.forEach(bound::add)
                }
            }

            /** Binds every word from [start] up to the first index at which [done] holds. */
            private fun bindUntil(
                start: Int,
                done: (Int) -> Boolean,
            ) {
                var at = start
                while (at < tokens.size && !done(at)) {
                    tokens.word(at)?.let(bound::add)
                    at++
                }
            }
        }
    }

    /**
     * The string constants a file can see by name ([Source]): a name resolves to the declarations of
     * it outside functions in the file itself, top-level ones of the file's package, and those the
     * file imports; a qualified name (`Words.NAME`, `a.b.NAME`) to those of that object or package.
     * It resolves only when the file binds no such name otherwise and all of them have one value made
     * of literals and such names, which do not refer back to themselves; a declaration of another
     * file counts with its value only when it is a `const val`.
     */
    private class Scope(
        sources: List<Source>,
    ) {
        private val topLevel: Map<Pair<String, String>, List<Declaration>> =
            sources
                .flatMap { source -> source.declarations.filter { it.container == null }.map { source.pkg to it } }
                .groupBy({ (pkg, declaration) -> pkg to declaration.name }, { it.second })

        private val members: Map<Pair<String?, String>, List<Declaration>> =
            sources
                .flatMap { it.declarations }
                .filter { it.container != null }
                .groupBy { it.container to it.name }

        fun resolve(
            operands: List<Operand>,
            source: Source,
        ): String? = resolve(operands, source, emptySet())

        private fun resolve(
            operands: List<Operand>,
            source: Source,
            seen: Set<Declaration>,
        ): String? {
            val out = StringBuilder()
            for (operand in operands) out.append(value(operand, source, seen) ?: return null)
            return out.toString()
        }

        private fun value(
            operand: Operand,
            source: Source,
            seen: Set<Declaration>,
        ): String? =
            when (operand) {
                is Literal -> text(operand.text.parts, source, seen)
                is Name -> named(operand.path, source, seen)
            }

        private fun text(
            parts: List<TextPart>,
            source: Source,
            seen: Set<Declaration>,
        ): String? {
            val out = StringBuilder()
            for (part in parts) {
                when (part) {
                    is TextPart.Chars -> out.append(part.text)
                    is TextPart.Template -> out.append(template(part.tokens, source, seen) ?: return null)
                }
            }
            return out.toString()
        }

        private fun template(
            tokens: List<KotlinToken>,
            source: Source,
            seen: Set<Declaration>,
        ): String? {
            val (operands, end) = concatenation(tokens, 0) ?: return null
            return if (end == tokens.size) resolve(operands, source, seen) else null
        }

        private fun named(
            path: List<String>,
            source: Source,
            seen: Set<Declaration>,
        ): String? {
            if (path.first() in source.bound) return null
            val candidates = if (path.size == 1) visible(path.single(), source) else qualified(path)
            return candidates
                .map { declaration ->
                    declaration.operands
                        ?.takeIf { declaration !in seen && (declaration.constant || declaration.source === source) }
                        ?.let { resolve(it, declaration.source, seen + declaration) }
                }.distinct()
                .singleOrNull()
        }

        private fun visible(
            name: String,
            source: Source,
        ): List<Declaration> =
            (
                source.declarations.filter { it.name == name } +
                    topLevel[source.pkg to name].orEmpty() +
                    source.imports.flatMap { imported(it, name) }
            ).distinct()

        /** What [import] brings in as [name]: `import p.NAME`, `import p.Object.NAME`, `import p.*`, `import p.Object.*`. */
        private fun imported(
            import: Import,
            name: String,
        ): List<Declaration> {
            val owner =
                when {
                    import.alias != null -> return emptyList()
                    import.star -> import.path
                    import.path.last() == name -> import.path.dropLast(1)
                    else -> return emptyList()
                }
            return topLevel[owner.joinToString(".") to name].orEmpty() + members[owner.lastOrNull() to name].orEmpty()
        }

        private fun qualified(path: List<String>): List<Declaration> =
            members[path[path.size - 2] to path.last()].orEmpty() +
                topLevel[path.dropLast(1).joinToString(".") to path.last()].orEmpty()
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

                code !in SAME_ESCAPES && code.isLetter() -> {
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
