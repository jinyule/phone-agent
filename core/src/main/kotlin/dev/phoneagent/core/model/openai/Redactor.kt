package dev.phoneagent.core.model.openai

import dev.phoneagent.core.text.UNICODE_SPACES
import dev.phoneagent.core.text.isUnicodeSpace
import kotlinx.serialization.json.JsonPrimitive
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Masks credentials in provider text before it reaches a [dev.phoneagent.core.model.ModelError]
 * message or cause, a [ProbeResult] or any diagnostic output (model-layer §2). Two layers: every
 * occurrence of the secrets a request used becomes [MASK], each as sent and in its standard JSON
 * string escaping (`"` → `\"`, `\` → `\\`: [forms]); then text shaped like a credential
 * (`Bearer …`, `sk-…`, JWTs) is masked whether or not this request used it. Error codes and
 * parameter names never match these shapes, so the diagnosis survives. A reader of raw provider
 * text masks only the exact forms ([exact]) and leaves the shapes until the text is parsed and
 * decoded: a shape matched on raw text stops at the first escape and leaves the rest of a key to
 * read once decoded. Text the provider wrote is shown as [quote] shows it: masked in place, or not
 * at all when an escape in it hides a credential. Reply content is never quoted ([Unquoted]).
 *
 * Every secret is matched exactly, however short: a length threshold would let a short real
 * credential through, and the shapes do not recognize values such as `test`. A local service that
 * needs no authentication uses `Credential.None`; a placeholder key it is given anyway is a
 * secret like any other, masked wherever it appears (and a reply that holds it is rejected).
 *
 * Content the model produced is never masked: a reply that holds a form of a secret is rejected
 * whole ([guard], [EchoGuard]).
 *
 * Every cut comes after masking, with the whole set of secrets the run has sent: callers redact
 * the full text, then cut it. A reader that must stop early reads [reach] bytes past its limit
 * and drops the [openEnd] of what it read: the start of a form of these secrets ([forms]), or of
 * a credential shape written plainly. A secret written with other escapes and cut inside is not
 * recognized there, and its first part stays (model-layer §2, known gaps).
 */
internal class Redactor(
    secrets: Iterable<String>,
) {
    private val secrets = secrets.filter { it.isNotEmpty() }.distinct()

    /** Each secret as sent and JSON-escaped; longest first, so a form that contains another is masked whole. */
    private val forms =
        this.secrets
            .flatMap { listOf(it, JsonPrimitive(it).toString().removeSurrounding("\"")) }
            .distinct()
            .sortedByDescending { it.length }

    /** How many UTF-8 bytes past a cut a reader must see so that every secret starting before it is whole. */
    val reach: Int = (forms.maxOfOrNull { it.encodeToByteArray().size } ?: 1) - 1

    /** A redactor that also masks [secret]. */
    fun with(secret: String?): Redactor = if (secret.isNullOrEmpty()) this else Redactor(secrets + secret)

    /** A fresh [EchoGuard] (one per reply) for the same secrets. */
    fun guard(): EchoGuard = if (forms.isEmpty()) EchoGuard.NONE else EchoGuard(forms)

    /**
     * [value] when masking leaves it as it is, else `null`. Identifiers (listed model ids, reply
     * ids, reported models, finish reasons) are kept whole or left out, never shown rewritten.
     */
    fun verbatim(value: String): String? = value.takeIf { text(it) == it }

    /** [text] with every credential masked: [exact], then `Bearer …` and the credential shapes. */
    fun text(text: String): String {
        val masked = maskBearer(exact(text))
        return Shape.entries.fold(masked) { acc, shape -> CredentialShapes.mask(acc, shape) }
    }

    /**
     * [text] with only the [forms] of the secrets masked, as sent and in their standard JSON
     * escaping. What a read of raw text masks before the text is parsed: a shape matched there
     * would stop at the first escape and leave the rest of a key to read once decoded.
     */
    fun exact(text: String): String {
        var masked = text
        for (form in forms) masked = masked.replace(form, MASK)
        return masked
    }

    /**
     * Text the provider wrote ([raw]: a field of an error body read decoded from JSON, an error
     * body that is not JSON, a redirect target) as a diagnosis quotes it. A secret written as sent
     * or in its standard escaping is masked in place ([exact]); when the lenient decoding
     * ([JsonEscapes.lenientDecode]) of what is left changes it and then shows a credential (a form
     * of a secret, an `sk-` key or a JWT), the text is not quoted at all ([WITHHELD]), since masking
     * it as written would miss what the escape hides and leave the rest readable; otherwise it is
     * masked as [text] masks it, so a credential shape with nothing to decode is masked in place
     * and `Bearer …` masks only the token after it. That too is withheld when the decoding changed
     * the text and what it shows, decoded, shows more than the decoded text masked as [text] masks
     * it ([showsNoMore]): masked as written, a gap written as an escape hides the token after it
     * (`Bearer\tx`), and an escape taken for the token leaves the token after it (`Bearer \n x`), as
     * a body cut by the read limit is quoted as written.
     */
    fun quote(raw: String): String {
        val masked = exact(raw)
        val decoded = JsonEscapes.lenientDecode(masked)
        val hides =
            decoded != masked &&
                (exact(decoded) != decoded || Shape.entries.any { CredentialShapes.find(decoded, 0, it) != null })
        if (hides) return WITHHELD
        val shown = text(masked)
        val showsMore = decoded != masked && !showsNoMore(JsonEscapes.lenientDecode(shown), text(decoded))
        return if (showsMore) WITHHELD else shown
    }

    /**
     * The length of the end of [masked] (what [text] returned for text a read limit cut off) that
     * may be the start of a credential that went on: the longest end that begins a [forms] entry, or a
     * `sk-` key or JWT the cut left too short for its shape. The reader drops it.
     */
    fun openEnd(masked: String): Int {
        val secret =
            (minOf(reach, masked.length) downTo 1).firstOrNull { n -> forms.any { masked.endsWithStartOf(it, n) } }
        val shape = CredentialShapes.openStart(masked)?.let { masked.length - it }
        return maxOf(secret ?: 0, shape ?: 0)
    }

    /**
     * [error] itself when no message it prints (causes and suppressed exceptions included) needs
     * masking; otherwise a stand-in that keeps the class names and stack traces of the first
     * [MAX_DEPTH] causes but carries only redacted messages and no suppressed exceptions.
     */
    fun cause(error: Throwable): Throwable = if (reachable(error).all(::clean)) error else Scrubbed(error, this, 0)

    private fun clean(error: Throwable): Boolean = error.message.let { it == null || text(it) == it }

    /** Every exception [error] prints, each once (chains may loop). */
    private fun reachable(error: Throwable): Set<Throwable> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val pending = ArrayDeque(listOf(error))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (seen.add(next)) {
                next.cause?.let(pending::addLast)
                pending.addAll(next.suppressed)
            }
        }
        return seen
    }

    /** A redacted copy of one exception in a cause chain. */
    private class Scrubbed(
        original: Throwable,
        redactor: Redactor,
        depth: Int,
    ) : Exception(
            "${original::class.java.name}: ${redactor.text(original.message.orEmpty())}",
            original.cause?.takeIf { it !== original && depth + 1 < MAX_DEPTH }?.let {
                Scrubbed(
                    it,
                    redactor,
                    depth + 1,
                )
            },
        ) {
        init {
            stackTrace = original.stackTrace
        }

        override fun toString(): String = message.orEmpty()
    }

    companion object {
        /** What a masked credential reads as. */
        const val MASK: String = "***"

        /** What [quote] gives for text that hides a credential behind its escapes. */
        const val WITHHELD: String = "(not shown: it holds a credential)"

        private const val MAX_DEPTH = 8

        /** Masks only credential-shaped text (no request secrets known). */
        val SHAPES_ONLY: Redactor = Redactor(emptyList())
    }
}

/** Whether the last [n] characters of this text are the first [n] of [form]. */
private fun String.endsWithStartOf(
    form: String,
    n: Int,
): Boolean = form.length > n && regionMatches(length - n, form, 0, n)

/**
 * [text] with the token after each `Bearer` masked (model-layer §2 rule 4): the word `bearer` and
 * the gap after it stay, and the token becomes [Redactor.MASK] together with any words ending in
 * `bearer` in a row before it, so no `Bearer` passes for the token: `Bearer Bearer x` shows
 * `Bearer ***`, `forbearer Bearer x` shows `forbearer ***`. When nothing follows the run, its last
 * word is the token. Case does not matter, and there is no word boundary before the word: an
 * escape a provider wrote as text right before it (`\nBearer`) ends in a letter and would leave
 * none. A word that ends in `bearer` (`forbearer x`) masks the word after it too, which only shows
 * less. The gap after a word is a run of code points each of the 25 White_Space characters
 * ([UNICODE_SPACES]) or a format (Cf), control (Cc) or unassigned (Cn) code point, so
 * `Bearer<NBSP>x`, `Bearer<ZWSP>x` and `Bearer<U+001C>x` mask `x`; unassigned counts so that a
 * format character newer than a platform's Unicode data is gap there too. A word is a run of
 * characters other than ASCII whitespace (space, tab, line feed, vertical tab, form feed, carriage
 * return), `"`, `'`, `,` and `;`, so a token with other White_Space, format or control characters
 * inside is masked whole: each the stricter reading of the two platforms (model-layer §2). A
 * bearer word of a run may end in gap code points, as word ends are ASCII: they are its gap, so
 * `Bearer Bearer<ZWSP> x` shows `Bearer ***`. It ends too where a quote follows those that would
 * otherwise be inside the word, after backslashes or spelled as an entity, and the token starts
 * there (`Bearer Bearer<ZWSP>\"x\"` and `Bearer Bearer<ZWSP>&quot;x&quot;` mask `x`). A token
 * that opens with a quote, after any backslashes (`\"`), is quoted: it is masked, with the
 * backslashes and its opening quote, up to the next quote of the same spelling, which stays, or to
 * the end of the text, whatever it holds (`Bearer "x y"` shows `Bearer ***"`). A quote is `"`,
 * `'` or an HTML reference to one: `&quot;` and `&apos;` in any case, or a numeric reference with
 * any leading zeros, decimal or hex (`&#039;`, `&#x22;`), which is the same spelling as every other
 * numeric reference to the same character ([quoteAt]); more of the same spelling right after it
 * open with it (`""x""` reads as `"x"`). Quotes with the end of the text right after them, or more
 * than one with White_Space right after them, open no quoted token, and the word rule applies. A
 * lone quote with White_Space right after it opens a token as any quote does (`Bearer " x"` shows
 * `Bearer ***"`), unless the same quote, written the same way (case aside), stands right before
 * `bearer`: then it is the closing one of a quoted scheme (`missing "Bearer " prefix` is shown
 * whole), it opens nothing at all, and the word after it is no token either. No
 * gap, no token: `Bearer"x"` is shown. One pass, in constant stack depth however long the run.
 */
private fun maskBearer(text: String): String {
    val masked = StringBuilder(text.length)
    var kept = 0
    var at = text.indexOf(SCHEME, ignoreCase = true)
    while (at >= 0) {
        val scheme = text.gapEnd(at + SCHEME.length)
        val end = if (scheme > at + SCHEME.length) text.tokenEnd(scheme, at) else NO_TOKEN
        if (end != NO_TOKEN) {
            masked.append(text, kept, scheme).append(Redactor.MASK)
            kept = end
        }
        at = text.indexOf(SCHEME, if (end == NO_TOKEN) at + 1 else end, ignoreCase = true)
    }
    return masked.append(text, kept, text.length).toString()
}

/**
 * The end of the token from [from] on, after the `bearer` at [bearer] and its gap, past the words
 * ending in `bearer` before it; [NO_TOKEN] when there is none. A bearer word of the run also ends
 * where a quote follows its gap code points ([gluedQuote]): `"` and `'` end a word, but backslashes
 * before them do not, and an entity ends one only at its `;`, after the rest of it. After a quote
 * that opens nothing, the last word of the run, up to such a quote, is the token.
 */
private fun String.tokenEnd(
    from: Int,
    bearer: Int,
): Int {
    var start = from
    var end = wordEnd(start)
    var lastOfRun = NO_TOKEN
    var glued = gluedQuote(start, end)
    while (glued == NO_TOKEN && isRunWord(start, end)) {
        lastOfRun = end
        start = gapEnd(end)
        end = wordEnd(start)
        glued = gluedQuote(start, end)
    }
    if (glued != NO_TOKEN) {
        lastOfRun = glued
        start = glued
    }
    val quoted = quotedEnd(start, bearer)
    return when {
        quoted == OPENS_NOTHING -> lastOfRun
        quoted != NO_TOKEN -> quoted
        end > start -> end
        else -> lastOfRun
    }
}

/**
 * The first index in the word from [start] to [end] where a quote, after any backslashes, follows
 * `bearer` and gap code points: the bearer word of the run ends there, and the token starts there.
 * [NO_TOKEN] when there is none. Each run of gap code points is walked back once, from the
 * backslash or `&` right after it.
 */
private fun String.gluedQuote(
    start: Int,
    end: Int,
): Int =
    (start until end).firstOrNull { at ->
        this[at] in QUOTE_STARTS_IN_A_WORD && isRunWord(start, at) && quoteAt(runEnd(at, BACKSLASH)) != null
    } ?: NO_TOKEN

/**
 * Where a quoted token from [from] on ends: after any backslashes, a quote and any more of the same
 * spelling ([quoteAt]), then text up to the next same spelling (its index) or the end of the text.
 * [OPENS_NOTHING] when White_Space follows a lone quote and the same quote, written the same way,
 * stands right before the `bearer` at [bearer]; [NO_TOKEN] when no quote opens there, or the end of
 * the text, or White_Space after more than one quote, follows the quotes.
 */
private fun String.quotedEnd(
    from: Int,
    bearer: Int,
): Int {
    val open = runEnd(from, BACKSLASH)
    val quote = quoteAt(open) ?: return NO_TOKEN
    var content = quote.end
    var next = quoteAt(content)
    while (next != null && next.spelling == quote.spelling) {
        content = next.end
        next = quoteAt(content)
    }
    val written = quote.end - open
    return when {
        content == length -> NO_TOKEN
        !this[content].isUnicodeSpace() -> closingQuote(content, quote.spelling)
        content != quote.end -> NO_TOKEN
        regionMatches(bearer - written, this, open, written, ignoreCase = true) -> OPENS_NOTHING
        else -> closingQuote(content, quote.spelling)
    }
}

/**
 * Whether the word from [start] to [end] is a bearer word of a run: it ends in `bearer` and then
 * gap code points, which are its gap, or it ends in `bearer` and a gap follows it.
 */
private fun String.isRunWord(
    start: Int,
    end: Int,
): Boolean {
    var stem = end
    while (stem > start) {
        val point = Character.codePointBefore(this, stem)
        if (!isGap(point)) break
        stem -= Character.charCount(point)
    }
    return stem - start >= SCHEME.length &&
        (stem < end || gapEnd(end) > end) &&
        regionMatches(stem - SCHEME.length, SCHEME, 0, SCHEME.length, ignoreCase = true)
}

private fun String.wordEnd(from: Int): Int {
    var end = from
    while (end < length && this[end].inWord()) end++
    return end
}

/** The end of the gap from [from] on, by code point (see [maskBearer]). */
private fun String.gapEnd(from: Int): Int {
    var end = from
    while (end < length) {
        val point = Character.codePointAt(this, end)
        if (!isGap(point)) break
        end += Character.charCount(point)
    }
    return end
}

/** Whether [point] is White_Space, or a format, control or unassigned code point. */
private fun isGap(point: Int): Boolean =
    when (Character.getType(point)) {
        FORMAT, CONTROL, UNASSIGNED -> true
        else -> Character.isBmpCodePoint(point) && point.toChar().isUnicodeSpace()
    }

/** ASCII whitespace, which ends a word: space, tab, line feed, vertical tab, form feed, carriage return. */
private fun Char.isAsciiSpace(): Boolean = this == ' ' || this in '\t'..'\r'

private fun Char.inWord(): Boolean = !isAsciiSpace() && this !in WORD_ENDS

private const val SCHEME = "bearer"

/** Characters other than whitespace that end a word. */
private const val WORD_ENDS = "\"',;"

private const val BACKSLASH = '\\'

/** What starts a quote inside a word: a backslash before one, or the `&` of an entity. */
private const val QUOTE_STARTS_IN_A_WORD = "\\&"

private const val FORMAT = Character.FORMAT.toInt()
private const val CONTROL = Character.CONTROL.toInt()
private const val UNASSIGNED = Character.UNASSIGNED.toInt()

/** No token after `bearer` and its gap: nothing to mask there. */
private const val NO_TOKEN = -1

/**
 * A quote that closes a quoted scheme: it opens no token, and leaves the word after it none either
 * (see [quotedEnd]).
 */
private const val OPENS_NOTHING = -2

/** A credential shape [Redactor.text] masks wherever it stands (model-layer §2), by the characters it starts with. */
internal enum class Shape(
    val prefix: String,
) {
    /** API keys: `sk-ant-api03-…` (Anthropic), `sk-…`, `sk-proj-…` (OpenAI style). */
    KEY("sk-"),

    /** JWTs (ChatGPT plan access tokens): header.payload.signature. */
    JWT("eyJ"),
}

/**
 * The credential shapes in provider text, each found in one pass from the left that reads every
 * character a bounded number of times, however the text is written (model-layer §2).
 *
 * A key character is an ASCII letter, a digit, `-` or `_`. A key is `sk-` and at least [MIN_PART]
 * key characters; a JWT is `eyJ` and at least [MIN_PART] key characters, a dot, at least
 * [MIN_PART] more, a dot, and the key characters after it. Each part takes every key character in
 * a row, so a dot or another character must end it. Both start a word: right before them stands
 * nothing, or neither an ASCII letter, digit or `_` nor a non-spacing mark that follows a letter or
 * digit (over other such marks). The first shape in the text wins, and the next one is looked for
 * after it. These are the rules of `\bsk-[A-Za-z0-9_-]{8,}` and
 * `\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]*` under java.util.regex, which take
 * time that grows with the square of a long run of near misses (`eyJ-eyJ-…`).
 */
internal object CredentialShapes {
    /** The first [shape] in [text] that starts at [from] or after it, or `null`. */
    fun find(
        text: CharSequence,
        from: Int,
        shape: Shape,
    ): IntRange? {
        var start = text.indexOf(shape.prefix, from)
        var end = NONE
        while (start >= 0 && end == NONE) {
            val word = startsWord(text, start)
            val first = if (word) keyEnd(text, start + shape.prefix.length) else NONE
            val longEnough = first - start - shape.prefix.length >= MIN_PART
            if (longEnough) end = if (shape == Shape.JWT) jwtEnd(text, first) else first
            // Any later start before [first] ends its first part there too, with fewer characters: it fails alike.
            if (end == NONE) start = text.indexOf(shape.prefix, if (word) first else start + 1)
        }
        return if (end == NONE) null else start until end
    }

    /** [text] with each [shape] in it replaced by [Redactor.MASK]. */
    fun mask(
        text: CharSequence,
        shape: Shape,
    ): String {
        val masked = StringBuilder(text.length)
        var kept = 0
        var found = find(text, 0, shape)
        while (found != null) {
            masked.append(text, kept, found.first).append(Redactor.MASK)
            kept = found.last + 1
            found = find(text, kept, shape)
        }
        return masked.append(text, kept, text.length).toString()
    }

    /**
     * Where a key or JWT still open at the end of [text] starts, or `null`: `sk-` with only key
     * characters after it, or `eyJ` with only key characters and dots after it, starting a word;
     * the first one wins. The rule of `(?:\bsk-[A-Za-z0-9_-]*|\beyJ[A-Za-z0-9_.-]*)\z`.
     */
    fun openStart(text: CharSequence): Int? {
        var keys = text.length
        while (keys > 0 && text[keys - 1].isKeyChar()) keys--
        var tokens = keys
        while (tokens > 0 && (text[tokens - 1].isKeyChar() || text[tokens - 1] == '.')) tokens--
        var at = tokens
        while (at < text.length && !opensAt(text, at, keys)) at++
        return at.takeIf { it < text.length }
    }

    /** Whether a shape that is open at the end starts at [at]; only key characters stand from [keys] on. */
    private fun opensAt(
        text: CharSequence,
        at: Int,
        keys: Int,
    ): Boolean {
        val prefix = (at >= keys && text.startsWith(Shape.KEY.prefix, at)) || text.startsWith(Shape.JWT.prefix, at)
        return prefix && startsWord(text, at)
    }

    /** Where a JWT whose header ends at [header] ends: a dot, a payload of [MIN_PART] or more, a dot, a signature. */
    private fun jwtEnd(
        text: CharSequence,
        header: Int,
    ): Int {
        val payload = if (text.getOrNull(header) == '.') keyEnd(text, header + 1) else NONE
        val signed = payload - header - 1 >= MIN_PART && text.getOrNull(payload) == '.'
        return if (signed) keyEnd(text, payload + 1) else NONE
    }

    /** The end of the key characters in a row from [from] on. */
    private fun keyEnd(
        text: CharSequence,
        from: Int,
    ): Int {
        var end = from
        while (end < text.length && text[end].isKeyChar()) end++
        return end
    }

    /** Whether a word starts at [at], as java.util.regex's `\b` before a word character decides it. */
    private fun startsWord(
        text: CharSequence,
        at: Int,
    ): Boolean {
        if (at == 0) return true
        val before = Character.codePointBefore(text, at)
        val asciiWord = before < ASCII_END && before != '-'.code && before.toChar().isKeyChar()
        val markedWord = Character.getType(before) == NON_SPACING_MARK && hasBase(text, at - 1)
        return !(asciiWord || markedWord)
    }

    /** Whether a letter or digit stands at [from], or before it with only non-spacing marks between. */
    private fun hasBase(
        text: CharSequence,
        from: Int,
    ): Boolean {
        var at = from
        while (at >= 0 && Character.getType(Character.codePointAt(text, at)) == NON_SPACING_MARK) at--
        return at >= 0 && Character.isLetterOrDigit(Character.codePointAt(text, at))
    }

    private fun Char.isKeyChar(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '-' || this == '_'

    /** The fewest key characters in a part of a key or a JWT, past its first characters. */
    private const val MIN_PART = 8

    /** No match. */
    private const val NONE = -1

    private const val ASCII_END = 0x80
    private const val NON_SPACING_MARK = Character.NON_SPACING_MARK.toInt()
}
