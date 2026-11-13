package dev.phoneagent.core.text

/*
 * Which characters are whitespace, written out, so text reads the same on the JVM and on Android.
 * A regex writes whitespace as a class of one of these sets (`[$UNICODE_SPACES]`,
 * `[^$UNICODE_SPACES]`, `[$ASCII_SPACES]`), never as `\s`: `\s` is the ASCII six on the JVM
 * and Unicode White_Space on Android, where java.util.regex is ICU (`verifyRegexPortability`
 * rejects it in shipped code, engineering-baseline §2). This package is a layer-0
 * contract (ADR 2026-11-01-core-contracts §18): it uses no other package, and every package of
 * core may use it, the isolated adb client too.
 */

/**
 * The Unicode White_Space characters, all 25: U+0009–U+000D, U+0020, U+0085, U+00A0, U+1680,
 * U+2000–U+200A, U+2028, U+2029, U+202F, U+205F and U+3000. Listed because [Char.isWhitespace]
 * misses U+0085 (NEXT LINE) and counts U+001C–U+001F, which are not spaces.
 */
public const val UNICODE_SPACES: String =
    "\t\n\u000B\u000C\r \u0085\u00A0\u1680" +
        "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A" +
        "\u2028\u2029\u202F\u205F\u3000"

/** The ASCII whitespace characters: space, tab, line feed, vertical tab, form feed, carriage return. */
internal const val ASCII_SPACES: String = " \t\n\u000B\u000C\r"

/** Whether this is one of [UNICODE_SPACES]. */
public fun Char.isUnicodeSpace(): Boolean = this in UNICODE_SPACES
