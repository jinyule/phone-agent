package dev.phoneagent.core.screen

import dev.phoneagent.core.text.UNICODE_SPACES
import java.time.YearMonth
import java.util.Locale

/**
 * Masks bank-card and PRC resident-id numbers in text that leaves the device (phase1 §4): screen
 * text for the model, device-side reasons in tool results, step-card summaries and typed text on
 * trajectory cards.
 *
 * - **What is a number**: digit groups (ASCII or fullwidth digits) joined by gaps, not glued to
 *   letters or digits. A gap is a run of any length of separators with at most two dashes in it:
 *   - spaces: the 25 Unicode White_Space characters ([UNICODE_SPACES]: line breaks, U+0085,
 *     U+00A0, U+2009, U+202F, U+3000 …);
 *   - invisible format characters (Unicode category Cf): U+200B zero-width space, U+200C and
 *     U+200D zero-width (non-)joiner, U+2060 word joiner, U+FEFF, U+00AD soft hyphen, bidi marks;
 *   - dashes: `-`, U+2010–U+2014, U+2212 minus sign, U+FE63 small hyphen-minus, U+FF0D.
 *
 *   So a number wrapped onto indented lines or spread over columns is still one number; whether
 *   it is a card or an id is then decided by its group sizes and its check character.
 * - **Field boundaries**: anything else between two groups ends the number: letters, CJK text,
 *   other punctuation (`/`, `.`, `_`, `·`, `*` …) or a third dash. Not supported, so they also end
 *   a number: other digit forms (Arabic-Indic, circled …), and combining marks, emoji or other
 *   characters outside the Basic Multilingual Plane between digits.
 * - **Trade-off**: fields that only spaces separate are not told apart from one number wrapped
 *   over lines. A phone number on one line and a number on the next (`13800138000⏎⏎    1001`)
 *   read as one run, and a card or id that some of their groups make is masked, with the parts of
 *   both fields it covers. This errs on the private side, and it is common: two mobile numbers
 *   written 3-4-4 on consecutive lines are masked about a third of the time, and two cards with
 *   only whitespace between them may be masked as one span. The labels below therefore name a kind
 *   only where it can hold. Fields with a field word between them (`电话 …⏎金额 …`) are never
 *   joined.
 * - **What is masked**: a card is 15–19 digits passing Luhn, in one group or in groups of at least
 *   three digits; an id is 17 digits plus a check character (`0`–`9` or `X`) with a valid region,
 *   birth date and ISO 7064 MOD 11-2 check, in one group or in groups of at least two characters
 *   (6-8-4, 4-4-4-4-2, …). A phone number or an amount on its own therefore stays readable. Every
 *   group of a run is tried as the start of a number, and numbers that overlap are masked as one
 *   span: a number before a card in the same run (`第 105 6222 …`) may be masked with it, but
 *   never leaves a part of the card readable.
 * - **Order-number exception**: a card-shaped number directly after an order, tracking, serial or
 *   invoice label (only spaces, colons or `#` in between, e.g. `订单号：…`, `运单号 …`,
 *   `Order No. …`) is left alone, unless a card word (银行卡, 卡号, 储蓄卡, 信用卡, 借记卡, 账号,
 *   card, …) is near the number: card words always win. Near is within 32 characters before the
 *   number or 12 after it, counted on the text as given. English labels and card words are read
 *   in ASCII on every platform ([Folded]): in lower case, with the few letters whose case
 *   folding is ASCII letters written out (ſ, ß, the ligatures ﬀ–ﬆ). A label written with any other
 *   letter that looks like an ASCII one (İ, ı, fullwidth letters) is no label, so its number is
 *   masked; in a card word İ and ı read as `i`. An English card word counts unless the character
 *   right before it in the text as given is a single ASCII letter once folded: a–z, A–Z, ſ and K,
 *   the case closure of the case-insensitive `[A-Za-z]` that hid card words on Android (ICU). On
 *   the JVM that class also held İ and ı, so a card word counts wherever either platform counted
 *   it, and ß or ﬀ written out as letters does not hide it. Screen text is folded first, every
 *   space run to one character (`ElementLines.clean`), so there a long run or blank lines do not
 *   push a card word away.
 *   Known gap: the other exits (device reasons, exception messages, card summaries) count every
 *   character of a space run, so a card word far enough behind a long run no longer cancels the
 *   exception there.
 *
 * A masked span is replaced as a whole, in place; everything around it is kept as it was. Its
 * label is a guess from the number's shape, and says so:
 * - one number on one line: its kind, marked as suspected, and its last four characters,
 *   `「疑似银行卡 尾号7890」`, `「疑似身份证 尾号123X」`;
 * - a span that joins several numbers or crosses a line break: `「已隐藏的号码」`, no kind and no
 *   tail, since those could come from fields that are no card or id at all (two phone numbers on
 *   two lines) or hide one of two cards.
 *
 * Linear in the text. Pure and thread-safe.
 */
public object SensitiveNumbers {
    /** [text] with every recognized card and id number replaced by its masked form; the rest is unchanged. */
    public fun mask(text: String): String {
        if (text.count(Char::isDigit) < MIN_CARD_DIGITS) return text
        // Same length as text, so every range found in it is a range of text.
        val plain = NumberRuns.plain(text)
        val out = StringBuilder()
        var copied = 0
        for (run in NumberRuns.of(plain)) {
            for ((range, masked) in numbersIn(text, plain, run)) {
                out.append(text, copied, range.first).append(masked)
                copied = range.last + 1
            }
        }
        return out.append(text, copied, text.length).toString()
    }

    /** Whether [digits] (only `0`–`9`) passes the Luhn check used by payment cards. */
    public fun isLuhnValid(digits: String): Boolean {
        require(digits.isNotEmpty() && digits.all { it in '0'..'9' }) { "Luhn input must be decimal digits" }
        val sum =
            digits.reversed().withIndex().sumOf { (index, char) ->
                val digit = char - '0'
                if (index % 2 == 0) digit else (digit * 2).let { if (it >= RADIX) it - RADIX + 1 else it }
            }
        return sum % RADIX == 0
    }

    /**
     * Whether [id] is a well-formed 18-character resident id: region code not starting with 0, a real
     * birth date in 1900–2099, and a valid ISO 7064 MOD 11-2 check character (`0`–`9` or `X`).
     */
    public fun isResidentIdValid(id: String): Boolean {
        val shaped = id.length == ID_LENGTH && id[0] in '1'..'9' && id.take(ID_LENGTH - 1).all { it in '0'..'9' }
        return shaped && hasValidBirthDate(id) && id.last().uppercaseChar() == idCheckChar(id)
    }

    /**
     * The spans to mask in [groups] (one run of [plain], a copy of [text]), in order, as (range,
     * label). Every group is tried as the start of a number, longest group sequence first, so a
     * number next to another one ("第 3 6222 …") is still found. Numbers that overlap are masked
     * as one span, so a number found from an earlier start never leaves the end of a later one
     * readable ("105   6222 0212 3456 7894"). A later number never ends inside an earlier one: the
     * earlier one would need a group on each side of it, and no card or id is that long. So a span
     * is one number (when later ones end with it, the longest) or several joined.
     */
    private fun numbersIn(
        text: String,
        plain: String,
        groups: List<IntRange>,
    ): List<Pair<IntRange, String>> {
        val found = mutableListOf<Pair<IntRange, String>>()
        var span: Span? = null
        for (first in groups.indices) {
            val (last, masked) = longestNumberFrom(plain, groups, first) ?: continue
            val open = span
            span =
                when {
                    open == null || first > open.last -> {
                        if (open != null) found += open.shown(text, groups)
                        Span(first, last, masked, joined = false)
                    }

                    last > open.last -> {
                        Span(open.first, last, masked, joined = true)
                    }

                    else -> {
                        open
                    }
                }
        }
        if (span != null) found += span.shown(text, groups)
        return found
    }

    /**
     * A span being built: its first and last group, the form of the number that ends it, and
     * whether it joins several numbers. Extending it costs the same however long it is.
     */
    private class Span(
        val first: Int,
        val last: Int,
        val masked: String,
        val joined: Boolean,
    ) {
        /**
         * The span's range of [text] and its label: the number's own form when it is one number on
         * one line, else [NEUTRAL], since a kind and tail taken from joined or wrapped digits may
         * belong to no real number.
         */
        fun shown(
            text: String,
            groups: List<IntRange>,
        ): Pair<IntRange, String> {
            val range = groups[first].first..groups[last].last
            val neutral = joined || range.any { text[it] in LINE_BREAKS }
            return range to if (neutral) NEUTRAL else masked
        }
    }

    /** The last group and masked form of the longest number starting at group [first], or `null`. */
    private fun longestNumberFrom(
        plain: String,
        groups: List<IntRange>,
        first: Int,
    ): Pair<Int, String>? {
        // A group longer than any card starts none, however long it is: not even copied.
        if (groups[first].count() > MAX_CARD_DIGITS) return null
        return (longestFrom(groups, first) downTo first).firstNotNullOfOrNull { last ->
            masked(plain, groups.subList(first, last + 1))?.let { last to it }
        }
    }

    /**
     * The last index of the longest group sequence from [first] that is not longer than any card or
     * id, so a long run of short groups costs a bounded number of checks per group.
     */
    private fun longestFrom(
        groups: List<IntRange>,
        first: Int,
    ): Int {
        var last = first
        var chars = groups[first].count()
        while (last < groups.lastIndex && chars + groups[last + 1].count() <= MAX_CARD_DIGITS) {
            last++
            chars += groups[last].count()
        }
        return last
    }

    /** The masked form of [groups] when they make an id or a card that is not exempt, else `null`. */
    private fun masked(
        plain: String,
        groups: List<IntRange>,
    ): String? {
        val chars = groups.joinToString("") { plain.substring(it) }
        val minGroup = groups.minOf { it.count() }
        val id = chars.length == ID_LENGTH && (groups.size == 1 || minGroup >= MIN_ID_GROUP) && isResidentIdValid(chars)
        if (id) return "「疑似身份证 尾号${chars.takeLast(KEPT)}」"
        val card =
            chars.length in MIN_CARD_DIGITS..MAX_CARD_DIGITS &&
                chars.all { it in '0'..'9' } &&
                (groups.size == 1 || minGroup >= MIN_CARD_GROUP) &&
                isLuhnValid(chars)
        val span = groups.first().first..groups.last().last
        return if (card && !isLabeledNotACard(plain, span)) "「疑似银行卡 尾号${chars.takeLast(KEPT)}」" else null
    }

    /** Whether the number at [span] directly follows an order-like label and no card word is near it. */
    private fun isLabeledNotACard(
        plain: String,
        span: IntRange,
    ): Boolean {
        val before = plain.substring(maxOf(0, span.first - CARD_WORD_BEFORE), span.first)
        val after = plain.substring(span.last + 1, minOf(plain.length, span.last + 1 + CARD_WORD_AFTER))
        val cardWord =
            listOf(before, after).any { window ->
                val folded = Folded(window, CARD_LETTERS)
                CARD_NAMES.containsMatchIn(folded.text) || folded.hasWord(CARD_WORDS)
            }
        return !cardWord && followsOrderLabel(plain, span.first)
    }

    /**
     * Whether an order label ends right before [start], with only spaces, colons or `#` (any number
     * of them) in between. Reads back over those, then at most [LABEL_WINDOW] characters (one more
     * where that would split a code point), so the cost does not grow with the text before the number.
     */
    private fun followsOrderLabel(
        plain: String,
        start: Int,
    ): Boolean {
        var end = start
        while (end > 0 && plain[end - 1] in LABEL_SEPARATORS) end--
        var from = maxOf(0, end - LABEL_WINDOW)
        if (from > 0 && Character.isLowSurrogate(plain[from])) from--
        val text = Folded(plain.substring(from, end)).text
        return generateSequence(ORDER_LABEL.find(text)) { ORDER_LABEL.find(text, it.range.first + 1) }
            .any { label -> label.value[0] !in 'a'..'z' || startsLabel(text, label.range.first) }
    }

    private fun hasValidBirthDate(id: String): Boolean {
        val year = id.substring(BIRTH_START, BIRTH_START + 4).toInt()
        val month = id.substring(BIRTH_START + 4, BIRTH_START + 6).toInt()
        val day = id.substring(BIRTH_START + 6, BIRTH_START + 8).toInt()
        return year in MIN_BIRTH_YEAR..MAX_BIRTH_YEAR && month in 1..MONTHS && YearMonth.of(year, month).isValidDay(day)
    }

    /** ISO 7064 MOD 11-2: weight of position i (from the left) is 2^(17 - i) mod 11. */
    private fun idCheckChar(id: String): Char {
        var weight = 1
        val weights = IntArray(ID_LENGTH - 1)
        for (i in ID_LENGTH - 2 downTo 0) {
            weight = weight * 2 % MOD
            weights[i] = weight
        }
        val sum = (0 until ID_LENGTH - 1).sumOf { (id[it] - '0') * weights[it] }
        val check = (MOD + 1 - sum % MOD) % MOD
        return if (check == RADIX) 'X' else '0' + check
    }

    private const val ID_LENGTH = 18
    private const val BIRTH_START = 6
    private const val MIN_BIRTH_YEAR = 1900
    private const val MAX_BIRTH_YEAR = 2099
    private const val MOD = 11
    private const val RADIX = 10
    private const val MONTHS = 12
    private const val MIN_CARD_DIGITS = 15
    private const val MAX_CARD_DIGITS = 19
    private const val MIN_CARD_GROUP = 3
    private const val MIN_ID_GROUP = 2
    private const val KEPT = 4
    private const val CARD_WORD_BEFORE = 32
    private const val CARD_WORD_AFTER = 12

    /** The label of a span that joins several numbers or crosses a line: no kind, no tail. */
    private const val NEUTRAL = "「已隐藏的号码」"

    /** What may stand between an order label and its number (on the plain copy: any space is ` `). */
    private const val LABEL_SEPARATORS = " :：#"

    /** The longest order label ("tracking number") and the character before it, for [startsLabel]. */
    private const val LABEL_WINDOW = 16

    /**
     * An order, tracking, serial or invoice label at the end of the [Folded] text before a
     * number. An English label (one that starts with an ASCII letter) counts only where it is a
     * word of its own ([startsLabel]).
     */
    private val ORDER_LABEL =
        Regex(
            "(?:(?:order|tracking|serial|invoice)(?: ?(?:no\\.?|number|id))?" +
                "|订单编号|运单编号|单号|订单|交易号|流水号|序列号|条形码|条码|发票号码|发票代码|发票号)\\z",
        )

    /**
     * İ and dotless ı, which the JVM's case-insensitive regexes read as `i` and ICU's did not: read
     * as `i` in card words, so "vısa" stays a card word on every platform. Order labels keep the
     * stricter reading, where they are no `i`.
     */
    private val CARD_LETTERS: Map<Int, String> = mapOf(0x130 to "i", 0x131 to "i")

    /** Chinese words that make a nearby number a card or account number, whatever label precedes it. */
    private val CARD_NAMES = Regex("银行卡|卡号|储蓄卡|信用卡|借记卡|银联|账号|帐号|账户|帐户")

    /**
     * English words that do the same, in [Folded] text, where each counts only at the start of a
     * word ([Folded.hasWord]): not in "discard", but in "ßcard".
     */
    private val CARD_WORDS = Regex("card|visa|mastercard|unionpay|debit|credit|account|acct|iban")
}

/**
 * Whether an English order label at [at] in the [Folded] [text] is a word of its own: the code
 * point before it, if any, is no ASCII letter, no combining mark (category M, also outside the
 * basic plane) and no dotless ı, which is a letter `i` to the JVM's case-insensitive regexes. So
 * neither `iorder`, `İorder` (lower-cased: i, U+0307, order) nor `ıorder` is a label. Read by
 * code point, as a regex lookbehind reads one only on Android (ICU), not on the JVM.
 */
private fun startsLabel(
    text: String,
    at: Int,
): Boolean {
    if (at == 0) return true
    val before = text.codePointBefore(at)
    return before !in 'a'.code..'z'.code && before != DOTLESS_I && Character.getType(before) !in MARKS
}

/** The categories of combining marks: nonspacing, enclosing and spacing combining (M). */
private val MARKS =
    setOf(Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK).map { it.toInt() }

/** LATIN SMALL LETTER DOTLESS I. */
private const val DOTLESS_I = 0x131

/**
 * [source] as the label regexes read it, the same on every platform: each code point as [letters]
 * writes it, else in lower case by [Locale.ROOT] (which also makes K, the Kelvin sign, a `k`), then
 * each letter whose case folding is several ASCII letters written out ([EXPANSIONS]), as ICU's
 * case-insensitive matching did on Android. Only windows of a text are folded, and only to answer
 * yes or no: no index into [text] reaches a masked span, which is cut from the original. For each
 * character of [text] the fold keeps the index in [source] of the code point it was written from,
 * to tell where a word starts there.
 */
internal class Folded(
    private val source: String,
    private val letters: Map<Int, String> = emptyMap(),
) {
    /** The folded text. */
    val text: String

    /** For each character of [text], the index in [source] of the code point it was written from. */
    private val origins: IntArray

    init {
        val folded = StringBuilder(source.length)
        val from = IntArray(source.length * MAX_WRITTEN)
        var at = 0
        while (at < source.length) {
            val point = source.codePointAt(at)
            for (c in letters[point] ?: String(Character.toChars(point)).lowercase(Locale.ROOT)) {
                for (written in EXPANSIONS[c] ?: c.toString()) {
                    from[folded.length] = at
                    folded.append(written)
                }
            }
            at += Character.charCount(point)
        }
        text = folded.toString()
        origins = from.copyOf(text.length)
    }

    /** Whether [word] matches somewhere in [text] where a word of [source] starts ([startsWord]). */
    fun hasWord(word: Regex): Boolean =
        generateSequence(word.find(text)) { word.find(text, it.range.first + 1) }.any { startsWord(it.range.first) }

    /**
     * Whether [at] in [text] is where a word of [source] starts: the start of a code point of the
     * source, after none or after one that is not a single ASCII letter once folded. Those letters
     * are the case closure of ICU's case-insensitive `[A-Za-z]` (a–z, A–Z, ſ, K), the old lookbehind
     * on Android; the JVM's also held İ and ı. Blocking only these, a card word is never hidden
     * where old ICU or the old JVM counted it. ß, ﬀ (several letters once folded), accented letters,
     * digits, punctuation and marks do not join the word after them.
     */
    private fun startsWord(at: Int): Boolean =
        at == 0 || (origins[at - 1] != origins[at] && !isOneLetter(source.codePointBefore(origins[at])))

    /** Whether [point] folds to exactly one ASCII letter. */
    private fun isOneLetter(point: Int): Boolean {
        val folded = Folded(String(Character.toChars(point))).text
        return folded.length == 1 && folded[0] in 'a'..'z'
    }
}

/** The most characters one character of the source is written as: ﬃ and ﬄ are three letters. */
private const val MAX_WRITTEN = 3

/** Letters written out by [Folded]: ß (and ẞ, lower-cased), long s, the Latin ligatures ﬀ–ﬆ. */
private val EXPANSIONS: Map<Char, String> =
    mapOf(
        '\u00DF' to "ss",
        '\u017F' to "s",
        '\uFB00' to "ff",
        '\uFB01' to "fi",
        '\uFB02' to "fl",
        '\uFB03' to "ffi",
        '\uFB04' to "ffl",
        '\uFB05' to "st",
        '\uFB06' to "st",
    )
