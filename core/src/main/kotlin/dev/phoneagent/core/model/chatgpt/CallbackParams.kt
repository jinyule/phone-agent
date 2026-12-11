package dev.phoneagent.core.model.chatgpt

import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * The parameters of a loopback callback (registration and sign-in, step 3), parsed strictly from
 * the raw query: `name=value` pairs joined by `&`, form-encoded (`+` is a space, `%XX` a byte, the
 * bytes UTF-8). Refused ([parse] gives `null`): an empty pair, a pair without `=`, an empty name
 * or value, a name given twice, a `%` not followed by two hex digits, bytes that are not UTF-8, no
 * `state`, both `code` and `error`, or neither. The fields RFC 6749 gives a range (Appendix A)
 * must be in it once decoded: `code` and `state` printable ASCII (`VSCHAR`); `error` and
 * `error_description` printable ASCII but `"` and `\` (`NQSCHAR`); `error_uri` a URI reference
 * in those characters but the space. Other names are allowed and ignored. An [Error] reads neither
 * `error_description` nor `error_uri`: there, one out of its range is dropped rather than
 * refusing the callback, so that a refusal with a description in other characters still ends
 * the attempt.
 *
 * Only a [Code] or an [Error] whose [state] is the attempt's ([answers]) ends the attempt.
 * `toString` shows no value.
 */
internal sealed class CallbackParams(
    /** The attempt's state as the callback carries it. */
    val state: String,
) {
    /** Whether [state] is [expected], compared in constant time. */
    fun answers(expected: String): Boolean =
        MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))

    /**
     * Authorized: [code] to exchange; [clientId] as the callback gives it, if at all. A `scope` it
     * carries is not read: the token response's scope decides plan use.
     */
    class Code(
        state: String,
        val code: String,
        val clientId: String?,
    ) : CallbackParams(state) {
        override fun toString(): String = "Code(***)"
    }

    /** Refused or failed: the OAuth [error] code, such as `access_denied`. */
    class Error(
        state: String,
        val error: String,
    ) : CallbackParams(state) {
        override fun toString(): String = "Error(***)"
    }

    companion object {
        /** [query] (the request target after `?`, as sent) as callback parameters, or `null`. */
        fun parse(query: String): CallbackParams? {
            val decoded =
                query.split('&').map { pair ->
                    pair.split('=', limit = 2).takeIf { it.size == 2 }?.let { (name, value) -> decoded(name, value) }
                }
            val fields = decoded.filterNotNull().toMap()
            val state = fields[STATE]
            val code = fields[CODE]
            val error = fields[ERROR]
            return when {
                !wellFormed(decoded, fields, denial = error != null && code == null) || state == null -> null
                code != null && error == null -> Code(state, code, fields[CLIENT_ID])
                error != null && code == null -> Error(state, error)
                else -> null
            }
        }
    }
}

/** [name] and [value] form-decoded, or `null` when either is not ([decode]). */
private fun decoded(
    name: String,
    value: String,
): Pair<String, String>? = decode(name)?.let { decodedName -> decode(value)?.let { decodedName to it } }

/**
 * Whether the [decoded] pairs make a callback: each one decoded, with a name and a value, no name twice (so that
 * [fields] holds them all), and each field in its range ([inRange]), but that in a [denial] the fields an
 * [CallbackParams.Error] does not read, `error_description` and `error_uri`, may be out of it.
 */
private fun wellFormed(
    decoded: List<Pair<String, String>?>,
    fields: Map<String, String>,
    denial: Boolean,
): Boolean =
    decoded.none { it == null || it.first.isEmpty() || it.second.isEmpty() } &&
        fields.size == decoded.size &&
        fields.all { (name, value) ->
            inRange(name, value) || (denial && (name == ERROR_DESCRIPTION || name == ERROR_URI))
        }

/** Whether [value] is in the range RFC 6749 Appendix A gives the field [name]; any value of another field is. */
private fun inRange(
    name: String,
    value: String,
): Boolean =
    when (name) {
        CODE, STATE -> value.all { it in VSCHAR }
        ERROR, ERROR_DESCRIPTION -> value.all { it in NQSCHAR }
        ERROR_URI -> value.all { it in URI_CHARS } && uriReference(value)
        else -> true
    }

/** Whether [text] parses as a URI reference. */
private fun uriReference(text: String): Boolean {
    val uri =
        try {
            URI(text)
        } catch (
            @Suppress("SwallowedException") malformed: URISyntaxException,
        ) {
            // Not a URI reference: the callback is refused, its text is not quoted anywhere.
            null
        }
    return uri != null
}

/**
 * What a callback must carry to end an attempt for [authorization]: the attempt's [state]; for a
 * code, a client id that fits (registration and sign-in, step 3). A new registration's callback
 * must bring an issued [ClientId]; a returning sign-in's may leave it out but must not name
 * another. A callback that does not fit is refused like a malformed one: never exchanged, and the
 * attempt goes on.
 */
internal class CallbackExpectation(
    private val state: String,
    private val authorization: Authorization,
) {
    /** What [params] ends the attempt with, or `null` when they do not end it. */
    fun check(params: CallbackParams): CallbackResult? =
        if (!params.answers(state)) {
            null
        } else {
            when (params) {
                is CallbackParams.Error -> CallbackResult.Denied(params.error)
                is CallbackParams.Code -> client(params.clientId)?.let { CallbackResult.Authorized(params.code, it) }
            }
        }

    /** The client id a code with [given] is exchanged with, or `null` when [given] does not fit. */
    private fun client(given: String?): ClientId? =
        when (authorization) {
            is Authorization.NewRegistration -> given?.let(ClientId::parse)
            is Authorization.Returning -> authorization.clientId.takeIf { given == null || given == it.value }
        }
}

/** A callback that ends its attempt. `toString` shows no value. */
internal sealed interface CallbackResult {
    /** Authorized: [code] to exchange with [clientId], issued (new registration) or the saved one. */
    class Authorized(
        val code: String,
        val clientId: ClientId,
    ) : CallbackResult {
        override fun toString(): String = "Authorized(***)"
    }

    /** The authorization server refused or failed: the OAuth [error] code, such as `access_denied`. */
    class Denied(
        val error: String,
    ) : CallbackResult {
        override fun toString(): String = "Denied(***)"
    }
}

/**
 * [text] form-decoded strictly: `+` is a space, `%XX` a byte, any other visible ASCII character
 * itself; the bytes must be UTF-8. `null` when any of that fails.
 */
private fun decode(text: String): String? {
    val bytes = ByteArray(text.length)
    var size = 0
    var at = 0
    var bad = false
    while (!bad && at < text.length) {
        val c = text[at]
        when {
            c == '+' -> {
                bytes[size++] = SPACE
                at += 1
            }

            c.code !in VISIBLE_ASCII -> {
                bad = true
            }

            c != '%' -> {
                bytes[size++] = c.code.toByte()
                at += 1
            }

            else -> {
                val escaped = if (at + 2 < text.length) hexByte(text, at + 1) else null
                bad = escaped == null
                bytes[size++] = escaped ?: 0
                at += ESCAPE_LENGTH
            }
        }
    }
    return if (bad) null else utf8(bytes, size)
}

/** The byte the two hex digits at [at] write, or `null`. */
private fun hexByte(
    text: String,
    at: Int,
): Byte? {
    val high = asciiHexDigit(text[at])
    val low = asciiHexDigit(text[at + 1])
    return if (high < 0 || low < 0) null else ((high shl NIBBLE_BITS) or low).toByte()
}

/** The first [size] of [bytes] as UTF-8, or `null` when they are not UTF-8. */
private fun utf8(
    bytes: ByteArray,
    size: Int,
): String? =
    try {
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, 0, size))
            .toString()
    } catch (
        @Suppress("SwallowedException") malformed: CharacterCodingException,
    ) {
        // Not UTF-8: the parameter is refused, its bytes are not quoted anywhere.
        null
    }

private const val STATE = "state"
private const val CODE = "code"
private const val ERROR = "error"
private const val CLIENT_ID = "client_id"
private const val ERROR_DESCRIPTION = "error_description"
private const val ERROR_URI = "error_uri"
private const val SPACE = ' '.code.toByte()
private const val ESCAPE_LENGTH = 3
private const val NIBBLE_BITS = 4
private val VISIBLE_ASCII = 0x21..0x7e

/** RFC 6749 `VSCHAR`: printable ASCII, the space included. */
private val VSCHAR = ' '..'~'

/** RFC 6749 `NQSCHAR`: [VSCHAR] without `"` and `\`. */
private val NQSCHAR: Set<Char> = VSCHAR.toSet() - setOf('"', '\\')

/** The characters RFC 6749 §4.1.2.1 allows in `error_uri`: [NQSCHAR] without the space. */
private val URI_CHARS: Set<Char> = NQSCHAR - ' '
