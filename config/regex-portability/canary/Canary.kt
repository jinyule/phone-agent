// Known-bad regexes for verifyRegexPortability (never compiled). Each one uses one construct of
// expected.txt and nothing else the check reports, so a construct that stops being reported
// fails the build; so does any line here, but the package and the plain imports, that reports
// nothing. The last ones are ways around the check that it must keep seeing (reviews r1 S2, r2
// and r3 S1); one reads a val of Support.kt, which is no constant there, and the Scanners come
// from Support.kt, so this file never names Scanner.
package canary

import canary.support.LOOSE
import canary.support.SEP
import canary.support.scannerFor
import java.util.regex.Pattern
import java.util.regex.Pattern as JPattern
import java.util.regex.Pattern.compile
import kotlin.text.RegexOption as Opt

private typealias Rx = Regex

val whitespace = Regex("""a\sb""")
val nonWhitespace = Regex("""\S+""")
val digit = Regex("""[\d]""")
val nonDigit = Regex("""\D""")
val word = Regex("""\w+""")
val nonWord = Regex("""\W""")
val boundary = Regex("""\bx""")
val nonBoundary = Regex("""\Bx""")
val horizontal = Regex("""\h""")
val nonHorizontal = Regex("""\H""")
val vertical = Regex("""\v""")
val nonVertical = Regex("""\V""")
val lineBreak = Regex("""\R""")
val grapheme = Regex("""\X""")
val endBeforeTerminator = Regex("""x\Z""")
val control = Regex("""\cA""")
val script = Regex("""\p{IsLatin}""")
val unknownEscape = Regex("""\y""")
val dot = Regex("a.b")
val dollar = Regex("x$")
val openBrace = Regex("""a{b""")
val closeBrace = Regex("""a}""")
val flags = Regex("""(?i)abc""")
val posix = Regex("""[[:alpha:]]""")
val nested = Regex("""[a[b]]""")
val intersection = Regex("""[a-z&&b]""")
val subtraction = Regex("""[a-z--b]""")
val unresolved = Regex(listOf("a").joinToString(""))

val ignoreCase = Regex("a", RegexOption.IGNORE_CASE)
val multiline = Regex("a", RegexOption.MULTILINE)
val dotMatchesAll = Regex("a", RegexOption.DOT_MATCHES_ALL)
val comments = Regex("a", RegexOption.COMMENTS)
val canonEq = Regex("a", RegexOption.CANON_EQ)
val caseInsensitive = Pattern.compile("a", Pattern.CASE_INSENSITIVE)
val unicodeCase = Pattern.compile("a", Pattern.UNICODE_CASE)
val patternMultiline = Pattern.compile("a", Pattern.MULTILINE)
val dotAll = Pattern.compile("a", Pattern.DOTALL)
val patternComments = Pattern.compile("a", Pattern.COMMENTS)
val patternCanonEq = Pattern.compile("a", Pattern.CANON_EQ)
val unicodeClasses = Pattern.compile("a", Pattern.UNICODE_CHARACTER_CLASS)

val optionAlias = Regex("a", Opt.IGNORE_CASE)
val numericFlag = Pattern.compile("a", 2)
val sep = ", "; fun splitOn(sep: String) = Regex(sep)
val cut = ","; fun pieces(wide: Boolean) = run { val cut = if (wide) """\s+""" else ","; Regex(cut) }
val choice = if (wide) """\s""" else ","; val viaIf = Regex(choice)
val delimiter = scannerFor("a").useDelimiter("""\s*,""")
val skipped = scannerFor("a").skip("""\d""")
val crossFileVal = Regex(LOOSE)
fun inTemplate(s: String) = "${Regex("\\s+").matches(s)}"
val computed: String = "x"; get() = field + """\s+"""; val viaGetter = Regex(computed)
val factoryNext = scannerFor("a").next(SEP)
val factoryHasNext = scannerFor("a").hasNext(SEP)
val factorySkip = scannerFor("a").skip(SEP)
val implicitNext = with(scannerFor("a")) { next(SEP) }
val implicitToRegex = with("a") { toRegex() }
val elvisNext = with(scannerFor("a")) { null ?: next(SEP) }
val nextReference = listOf(SEP).map(scannerFor("a")::next)
val matchesReference = listOf("a").any { Pattern::matches.invoke(it, "a") }
