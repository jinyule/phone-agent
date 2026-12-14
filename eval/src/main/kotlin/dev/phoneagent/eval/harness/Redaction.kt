package dev.phoneagent.eval.harness

import dev.phoneagent.eval.mcp.Secret
import kotlinx.serialization.json.JsonPrimitive

/**
 * What the harness does to text before it goes into a run directory: each of [secrets] (the
 * gateway key, the MCP token) becomes `{{secret:<n>}}`, as written and as it reads inside a JSON
 * string once or twice (a string in a log line, then inside `argsJson`); then the text must hold
 * nothing shaped like a credential, the shapes a fixture is refused for: an `sk-` key, a JWT, a
 * `Bearer` token. A shape found fails as a [HarnessException] naming the file, the line and the
 * shape, never the text, and nothing is written.
 */
internal class Redaction(
    private val secrets: List<Secret>,
) {
    /** [text] for [file], redacted and checked. */
    fun clean(
        file: String,
        text: String,
    ): String {
        val redacted = redact(text)
        check(file, redacted)
        return redacted
    }

    /** [text] with every form of every secret replaced by its placeholder, longest form first. */
    fun redact(text: String): String {
        var result = text
        secrets.forEachIndexed { index, secret ->
            for (form in forms(secret.reveal())) result = result.replace(form, placeholder(index + 1))
        }
        return result
    }

    /** Whether [bytes] hold any form of any secret, as UTF-8: a file that is not text cannot be redacted. */
    fun holdsSecret(bytes: ByteArray): Boolean {
        val bytesAsText = String(bytes, Charsets.ISO_8859_1)
        return secrets.any { secret ->
            forms(secret.reveal()).any { String(it.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1) in bytesAsText }
        }
    }

    private fun check(
        file: String,
        text: String,
    ) {
        text.lineSequence().forEachIndexed { index, line ->
            for ((shape, pattern) in SHAPES) {
                if (pattern.containsMatchIn(line)) {
                    throw HarnessException("$file line ${index + 1} holds text shaped like a $shape; nothing written")
                }
            }
        }
    }

    companion object {
        /** The placeholder of the [n]-th secret (from 1). */
        fun placeholder(n: Int): String = "{{secret:$n}}"
    }
}

/** [raw] as written and as it reads inside a JSON string once and twice, longest first. */
private fun forms(raw: String): List<String> =
    listOf(raw, escaped(raw), escaped(escaped(raw))).distinct().sortedByDescending { it.length }

/** [value] as it reads inside a JSON string, without the quotes. */
private fun escaped(value: String): String = JsonPrimitive(value).toString().let { it.substring(1, it.length - 1) }

private val SHAPES: List<Pair<String, Regex>> =
    listOf(
        // Not after an ASCII letter, digit or _: "risk-assessment" and "mask-sensitive" are prose, not
        // keys. A look-behind of one char, not \b, which takes time on long runs of combining marks.
        "sk- key" to Regex("""(?<![A-Za-z0-9_])sk-[A-Za-z0-9_-]{8,}"""),
        // Only at the start of a run of its chars, each part taken whole: a long run is read once.
        "JWT" to Regex("""(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{4,}+\.[A-Za-z0-9_-]{4,}+\.[A-Za-z0-9_-]{4,}"""),
        "Bearer token" to Regex("""(?i)(?<![A-Za-z0-9_])bearer\s+[A-Za-z0-9._~+/-]{8,}"""),
    )
