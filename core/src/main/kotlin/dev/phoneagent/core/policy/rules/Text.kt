package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.text.UNICODE_SPACES
import dev.phoneagent.core.text.isUnicodeSpace
import java.text.Normalizer
import java.util.Locale

/**
 * The one text normalization every list is matched with, so lists are written in plain form.
 *
 * [idWords] is adapted from Mika's `IrreversibleDetector` (Copyright 2026 wangzan101,
 * Apache-2.0). Modified by PhoneAgent contributors: also splits camel case and dots, and the
 * normalization adds NFKC, zero-width removal and traditional-to-simplified folding. See NOTICE.
 */
internal object Text {
    /** Android package names are at most this long; anything longer is not one. */
    private const val PACKAGE_MAX = 255

    /** A run of whitespace: the 25 White_Space characters on every platform. */
    private val WHITESPACE = Regex("[$UNICODE_SPACES]+")
    private val CAMEL = Regex("([a-z0-9])([A-Z])")
    private val ID_SEPARATORS = Regex("[_.\\-]+")

    /** Traditional characters of the vocabulary and their simplified forms, in pairs. */
    private const val TRADITIONAL_PAIRS =
        "萬万與与買买價价會会協协單单歷历曆历發发號号後后員员唄呗圖图塊块備备復复實实寶宝帳账賬账應应開开強强" +
            "錄录態态總总懸悬戶户報报搶抢撥拨擇择據据數数無无顯显暫暂權权來来歐欧溝沟點点狀状現现碼码確确礙碍" +
            "簡简紅红約约紋纹線线細细結结絕绝統统繼继續续緩缓繳缴聯联職职臉脸裝装視视計计訂订認认議议訊讯記记" +
            "許许論论設设訪访證证評评識识試试話话詳详語语說说請请調调敗败貨货購购費费賞赏轉转載载輔辅輸输過过" +
            "還还進进選选遞递錢钱銀银鎖锁鍵键鎊镑閉闭問问閱阅隱隐項项順顺須须預预頻频額额馬马驗验刪删擊击動动" +
            "關关憑凭別别幣币佈布況况廠厂臺台啟启啓启內内機机係系繫系註注銷销獲获簽签誌志畫画傳传匯汇儲储"

    private val SIMPLIFIED: Map<Char, Char> = TRADITIONAL_PAIRS.chunked(2).associate { it[0] to it[1] }

    /**
     * Whether [text] is an Android package name: dot-separated segments of ASCII letters, digits
     * and `_`, each starting with a letter, at least two, at most [PACKAGE_MAX] characters. Checked
     * character by character, so input of any length is safe.
     */
    fun isPackage(text: String): Boolean {
        val segments = if (text.length <= PACKAGE_MAX) text.split('.') else emptyList()
        return segments.size >= 2 && segments.all(::isSegment)
    }

    /** NFKC (full-width forms become ASCII, ￥ becomes ¥), lower case, simplified, whitespace and zero-width removed. */
    fun compact(raw: String): String = normalize(raw).filterNot(Char::isWhitespace)

    /**
     * The end of the longest start of [raw] of at most [max] normalized characters, each code
     * point counted as the characters it has in [compact] form: whitespace and zero-width ones
     * none, one that NFKC writes as several ("℡" is "tel") that many. Stops at [max], so it costs
     * time in proportion to what it reads.
     */
    fun prefix(
        raw: String,
        max: Int,
    ): Int {
        var counted = 0
        var end = 0
        while (end < raw.length) {
            val next = raw.offsetByCodePoints(end, 1)
            val c = raw[end]
            val weight =
                when {
                    c.isWhitespace() -> 0
                    c.code < ASCII_END -> 1
                    else -> compact(raw.substring(end, next)).length
                }
            if (counted + weight > max) return end
            counted += weight
            end = next
        }
        return end
    }

    /** Like [compact], but whitespace runs collapse to one space and the ends are trimmed. */
    fun spaced(raw: String): String = normalize(raw).trim().replace(WHITESPACE, " ")

    /** [compact] without trailing punctuation or symbols ("发送！" → "发送", "ok." → "ok"). */
    fun bare(raw: String): String = compact(raw).trimEnd { !it.isLetterOrDigit() }

    /** [raw] in [normalize] form with its amounts that carry a currency mark, in [digits], replaced by a space. */
    fun withoutMoney(
        raw: String,
        digits: Digits,
    ): String = normalize(raw).replace(digits.money, " ")

    /** What a label says without its bracketed notes, amounts and counts (in [digits]), in [compact] form. */
    fun words(
        raw: String,
        digits: Digits,
    ): String = stripped(raw, digits).filterNot(Char::isWhitespace)

    /** [words] in [spaced] form, for English phrases. */
    fun phrase(
        raw: String,
        digits: Digits,
    ): String = stripped(raw, digits).trim().replace(WHITESPACE, " ")

    private fun stripped(
        raw: String,
        digits: Digits,
    ): String = withoutNotes(normalize(raw)).replace(digits.numbers, " ")

    /** Words of a resource id's last segment: split at `_`, `-`, `.` and camel case, lower case. */
    fun idWords(resourceId: String): List<String> =
        resourceId
            .substringAfterLast('/')
            .replace(CAMEL, "$1_$2")
            .lowercase(Locale.ROOT)
            .split(ID_SEPARATORS)
            .filter(String::isNotEmpty)

    /**
     * NFKC, lower case, simplified, every White_Space character a space (NFKC keeps U+0085, U+1680,
     * U+2028 and U+2029, which [Char.isWhitespace] and `trim` do not all know), and without
     * invisible code points ([invisible]); one pass over the code points.
     */
    private fun normalize(raw: String): String {
        Work.characters.add(raw.length.toLong())
        val folded = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return buildString(folded.length) {
            var at = 0
            while (at < folded.length) {
                val point = folded.codePointAt(at)
                val c = folded[at]
                when {
                    invisible(point) -> Unit
                    c.isUnicodeSpace() -> append(' ')
                    Character.isBmpCodePoint(point) -> append(SIMPLIFIED[c] ?: c)
                    else -> appendCodePoint(point)
                }
                at += Character.charCount(point)
            }
        }
    }
}

/**
 * How the digits of amounts and counts are read ([Text.words], [Text.phrase], [Text.withoutMoney]):
 * ASCII ones only, as `\d` reads them on the JVM, or those of every script, as it does on Android
 * (ICU). Digits left in a text may hide a word or lengthen a label; neither reading is the stricter
 * on every text, so [Lexicon] reads each text both ways and keeps the more severe finding
 * (policy-rules.md §3.2). The two differ in their digits only.
 *
 * @property numbers amounts and counts ("¥1,299.00", "123.45 元", "3件"), after normalization. Runs
 *   of spaces inside are bounded, so a match costs time in proportion to what it covers.
 * @property money amounts with a currency mark ("¥20", "20 元", "US$5/月", "¥15起"), after
 *   normalization. Every run of spaces inside is bounded and a number starts only where no digit
 *   precedes, so a match costs time in proportion to what it covers. The digit before is looked for
 *   as one or two UTF-16 units (`{1,2}`) because the JVM reads a lookbehind by units and a digit
 *   outside the basic plane takes two.
 */
internal enum class Digits(
    val numbers: Regex,
    val money: Regex,
) {
    /** `[0-9]`. */
    ASCII(
        Regex(NUMBER_MARK + "[0-9][0-9,.]*" + NUMBER_UNIT),
        Regex(MONEY_MARK + "[0-9][0-9,.]*" + MONEY_MARKED + "(?<![.,]|[0-9]{1,2})[0-9][0-9,.]*" + MONEY_WORDED),
    ),

    /** `\p{Nd}`: the decimal digits of every script. */
    ANY(
        Regex(NUMBER_MARK + "\\p{Nd}[\\p{Nd},.]*" + NUMBER_UNIT),
        Regex(
            MONEY_MARK + "\\p{Nd}[\\p{Nd},.]*" + MONEY_MARKED + "(?<![.,]|\\p{Nd}{1,2})\\p{Nd}[\\p{Nd},.]*" +
                MONEY_WORDED,
        ),
    ),
}

/** One whitespace character in a regex: any of the 25 White_Space characters, on every platform. */
private const val SPACES = "[$UNICODE_SPACES]"

/** Currency words after an amount, in [Text.compact] form, as one regex group. */
private const val CURRENCY_WORDS = "(?:元|块|美元|港元|港币|欧元|英镑|日元|rmb|cny|usd|hkd|eur|gbp|jpy)"

/** What may come before the number of [Digits.numbers]: a currency mark, then spaces. */
private const val NUMBER_MARK = "(?:us\\$|hk\\$|nt\\$|s\\$|a\\$|c\\$|rmb|cny|usd|hkd|eur|gbp|jpy|[$¥€£])?$SPACES{0,8}"

/** What may come after the number of [Digits.numbers]: 万, then a currency word or a counter. */
private const val NUMBER_UNIT =
    "$SPACES{0,8}万?$SPACES{0,8}(?:元|块|美元|港元|港币|欧元|英镑|日元|rmb|cny|usd|hkd|eur|gbp|jpy|件|个|份|项|张|次)?"

/** The start of [Digits.money], up to the number of its first form: a currency mark, then spaces. */
private const val MONEY_MARK = "(?:(?:(?:us|hk|nt|s|a|c)\\$|rmb|cny|usd|hkd|eur|gbp|jpy|[$¥€£])$SPACES{0,8}"

/** After the number of [Digits.money]'s first form, then the start of its second (a number and a word). */
private const val MONEY_MARKED = "(?:$SPACES{0,8}万)?(?:$SPACES{0,8}$CURRENCY_WORDS)?|"

/** After the number of [Digits.money]'s second form: the currency word, then a period and 起. */
private const val MONEY_WORDED =
    "(?:$SPACES{0,8}万)?$SPACES{0,8}$CURRENCY_WORDS)" +
        "(?:$SPACES{0,8}(?:/|每)$SPACES{0,8}(?:月|年|季|周|天|month|year|mo|yr))?(?:$SPACES{0,8}起)?"

/**
 * [point] shows nothing and may sit inside a word: a format character (zero-width ones, also
 * outside the basic plane) or one of the other default-ignorable code points of Unicode, such
 * as the grapheme joiner, variation selectors and Hangul fillers ([IGNORABLE]).
 */
private fun invisible(point: Int): Boolean =
    Character.getType(point) == Character.FORMAT.toInt() || IGNORABLE.any { point in it }

/**
 * The default-ignorable code points of Unicode (DerivedCoreProperties) that are not format
 * characters: the grapheme joiner, Hangul fillers, Khmer inherent vowels, Mongolian selectors,
 * variation selectors, and reserved ranges kept invisible.
 */
private val IGNORABLE: List<IntRange> =
    listOf(
        0x034F..0x034F,
        0x115F..0x1160,
        0x17B4..0x17B5,
        0x180B..0x180F,
        0x2065..0x2065,
        0x3164..0x3164,
        0xFE00..0xFE0F,
        0xFFA0..0xFFA0,
        0xFFF0..0xFFF8,
        0xE0000..0xE0FFF,
    )

/** ASCII characters are their own normalized form, but for upper case, which lower case does not lengthen. */
private const val ASCII_END = 128

/** Brackets that open a note ("《服务协议》", "（共计¥88）", "(3)") and those that close one, of any kind. */
private const val OPENERS = "(（[【《〈「『<"
private val CLOSERS = charArrayOf(')', '）', ']', '】', '》', '〉', '」', '』', '>')

/**
 * [text] with every bracketed note replaced by a space: from an opening bracket to the next closing
 * one of any kind; an opening bracket with no closing one after it stays. Notes are not part of
 * what a button says it does. One pass over [text]: each character is looked at a bounded number
 * of times.
 */
private fun withoutNotes(text: String): String {
    val last = text.lastIndexOfAny(CLOSERS)
    val out = StringBuilder(text.length)
    var at = 0
    while (at < text.length) {
        if (at < last && text[at] in OPENERS) {
            out.append(' ')
            at = text.indexOfAny(CLOSERS, at + 1) + 1
        } else {
            out.append(text[at])
            at++
        }
    }
    return out.toString()
}

private fun isSegment(segment: String): Boolean =
    segment.isNotEmpty() && segment[0].isAsciiLetter() &&
        segment.all { it.isAsciiLetter() || it in '0'..'9' || it == '_' }

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
