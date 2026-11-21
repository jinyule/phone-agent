package dev.phoneagent.core.model.chatgpt

import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** The three decoded segments of a compact JWS whose header and payload are strict JSON objects. */
internal class CompactJws(
    val header: JsonObject,
    val payload: JsonObject,
    val encoded: List<String>,
)

/**
 * [token] as a compact JWS: at most [MAX_TOKEN_LENGTH] characters, three segments each non-empty
 * base64url in its one canonical form, header and payload strict JSON objects ([strictObject]).
 */
internal fun compact(token: String): CompactJws? {
    val encoded = token.split('.').takeIf { token.length <= MAX_TOKEN_LENGTH && it.size == JWS_PARTS }
    val decoded = encoded?.map(::canonicalBase64Url)?.takeIf { null !in it }?.filterNotNull()
    val header = decoded?.let { strictObject(it[0]) }
    val payload = decoded?.let { strictObject(it[1]) }
    return if (encoded != null && header != null && payload != null) CompactJws(header, payload, encoded) else null
}

/** [segment] decoded, when it is non-empty base64url in its one canonical form (no padding, zero spare bits). */
private fun canonicalBase64Url(segment: String): ByteArray? {
    val bytes = segment.takeIf { BASE64URL_SEGMENT.matches(it) }?.let { decodeOrNull(it) }
    return bytes?.takeIf { BASE64URL.encodeToString(it) == segment }
}

private fun decodeOrNull(segment: String): ByteArray? =
    try {
        Base64.getUrlDecoder().decode(segment)
    } catch (ignoredBadLength: IllegalArgumentException) {
        // A length base64 cannot have (one character past a group).
        null
    }

private const val JWS_PARTS = 3
private val BASE64URL_SEGMENT = Regex("[A-Za-z0-9_-]+")
