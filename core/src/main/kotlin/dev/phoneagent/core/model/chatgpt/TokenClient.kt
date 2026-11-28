package dev.phoneagent.core.model.chatgpt

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl

/**
 * A token response that passed the checks at the boundary: every token visible ASCII
 * without blanks and at most [MAX_TOKEN_LENGTH] characters, so the value sent later is the value
 * received, byte for byte; a `Bearer` type; a lifetime of [MIN_LIFETIME_S]..[MAX_LIFETIME_S]
 * seconds; a refresh token, a new one on refresh. [scopes] is `null` when the response named none
 * (the grant is unchanged). [idToken] is unchecked here ([IdTokenVerifier]).
 */
internal class Grant(
    val accessToken: String,
    val refreshToken: String,
    val idToken: String?,
    val expiresInS: Long,
    val scopes: Set<String>?,
) {
    override fun toString(): String = "Grant(***)"
}

/** What a code exchange or a refresh came to. */
internal sealed interface TokenReply {
    /** A 200 whose body passed the checks ([Grant]). */
    class Granted(
        val grant: Grant,
    ) : TokenReply

    /** No byte of the request went out ([Posted.NotSent]): the token sent is as good as before. */
    data object NotSent : TokenReply

    /**
     * A 4xx with an OAuth error body: the server read the request and turned it down with [code]
     * (`[a-z0-9_.]{1,64}`, else the body does not count as one). [retryAfterMs] from a
     * `Retry-After` in seconds.
     */
    class Refused(
        val code: String,
        val status: Int,
        val retryAfterMs: Long?,
    ) : TokenReply

    /**
     * The server may have acted on the request and what it did is not known: a failure after the
     * request started to go out, a timeout, a cut or oversized body, any 5xx (with an OAuth error
     * or not), a 4xx without one, any other status, or a 200 whose body fails the checks.
     */
    data object Unknown : TokenReply
}

/** What one revocation POST came to (RFC 7009 §2.2). */
internal enum class Revoked {
    /** 200: revoked, or the token was no longer valid. */
    CONFIRMED,

    /** Any other status but 5xx: the server turned it down, and asking again will not change that. */
    REFUSED,

    /** Not sent, no answer, or a 5xx: worth another try. */
    FAILED,
}

/**
 * The token and revocation endpoints ([TokenClient]); a port so sign-in and the session
 * coordinator can be tested alone.
 */
internal interface TokenEndpoint {
    /** Exchanges [code] with the attempt's [verifier] and the exact [redirectUri] it authorized with. */
    suspend fun exchange(
        code: String,
        clientId: ClientId,
        redirectUri: String,
        verifier: String,
    ): TokenReply

    /** Renews with [refreshToken]; no `scope`, so the grant stays as it is. */
    suspend fun refresh(
        clientId: ClientId,
        refreshToken: String,
    ): TokenReply

    /** One POST revoking [refreshToken] at [url], the discovered revocation endpoint ([Discovery]). */
    suspend fun revoke(
        url: HttpUrl,
        clientId: ClientId,
        refreshToken: String,
    ): Revoked
}

/**
 * The token endpoint (registration and sign-in step 3; accounts and sessions, "Refreshing tokens"
 * and "End the renewable session"): form POSTs through [http], each sent at most once.
 */
internal class TokenClient(
    private val endpoints: ChatGptEndpoints,
    private val http: AuthHttp,
) : TokenEndpoint {
    override suspend fun exchange(
        code: String,
        clientId: ClientId,
        redirectUri: String,
        verifier: String,
    ): TokenReply {
        val form =
            listOf(
                "grant_type" to "authorization_code",
                "client_id" to clientId.value,
                "code" to code,
                "code_verifier" to verifier,
                "redirect_uri" to redirectUri,
                "resource" to ChatGptEndpoints.RESOURCE,
            )
        return reply(http.post(endpoints.token, form), replaced = null)
    }

    override suspend fun refresh(
        clientId: ClientId,
        refreshToken: String,
    ): TokenReply {
        val form =
            listOf(
                "grant_type" to "refresh_token",
                "client_id" to clientId.value,
                "refresh_token" to refreshToken,
                "resource" to ChatGptEndpoints.RESOURCE,
            )
        return reply(http.post(endpoints.token, form), replaced = refreshToken)
    }

    override suspend fun revoke(
        url: HttpUrl,
        clientId: ClientId,
        refreshToken: String,
    ): Revoked {
        val form =
            listOf(
                "token" to refreshToken,
                "token_type_hint" to "refresh_token",
                "client_id" to clientId.value,
            )
        val posted = http.post(url, form)
        return when {
            posted !is Posted.Answered -> Revoked.FAILED
            posted.status == OK -> Revoked.CONFIRMED
            posted.status >= SERVER_ERRORS -> Revoked.FAILED
            else -> Revoked.REFUSED
        }
    }
}

private fun reply(
    posted: Posted,
    replaced: String?,
): TokenReply =
    when (posted) {
        is Posted.NotSent -> TokenReply.NotSent
        is Posted.Unanswered -> TokenReply.Unknown
        is Posted.Answered -> answered(posted, replaced)
    }

private fun answered(
    posted: Posted.Answered,
    replaced: String?,
): TokenReply {
    val json = posted.body?.let(::strictObject)
    val refused = { code: String -> TokenReply.Refused(code, posted.status, retryAfterMs(posted.retryAfter)) }
    val reply =
        when (posted.status) {
            OK -> json?.let { grant(it, replaced) }?.let(TokenReply::Granted)
            in CLIENT_ERRORS -> json?.let(::errorCode)?.let(refused)
            else -> null
        }
    return reply ?: TokenReply.Unknown
}

/** [json] as a [Grant], or `null` when any check fails ([Grant]). */
internal fun grant(
    json: JsonObject,
    replaced: String?,
): Grant? {
    val access = token(json["access_token"])
    val refresh = token(json["refresh_token"])?.takeIf { it != replaced }
    val lifetime = jsonInteger(json["expires_in"])?.takeIf { it in MIN_LIFETIME_S..MAX_LIFETIME_S }
    val scopes = optional(json["scope"], ::scopes)
    val idToken = optional(json["id_token"], ::token)
    val typed =
        jsonString(json["token_type"]).equals("Bearer", ignoreCase = true) &&
            optional(json["earliest_refresh_at"], ::jsonInteger) != null
    return when {
        !typed || access == null || refresh == null -> null
        lifetime == null || scopes == null || idToken == null -> null
        else -> Grant(access, refresh, idToken.value, lifetime, scopes.value)
    }
}

/**
 * An optional member: [Present] of what [read] makes of it, `Present(null)` when absent or `null`,
 * `null` when [read] refuses it.
 */
private fun <T : Any> optional(
    element: JsonElement?,
    read: (JsonElement) -> T?,
): Present<T>? = if (element == null || element == JsonNull) Present(null) else read(element)?.let { Present(it) }

/** A checked optional value: [value] is `null` when the member was absent. */
private class Present<T : Any>(
    val value: T?,
)

/** A token: a JSON string of [tokenShaped] text. */
private fun token(element: JsonElement?): String? = jsonString(element)?.takeIf(::tokenShaped)

/** Whether [text] has a token's shape: visible ASCII without blanks, 1..[MAX_TOKEN_LENGTH] characters. */
internal fun tokenShaped(text: String): Boolean = text.length in 1..MAX_TOKEN_LENGTH && text.all { it in VISIBLE }

/** `scope`: space-separated scope tokens (RFC 6749 §3.3), or `null` when it is not that. */
private fun scopes(element: JsonElement): Set<String>? =
    jsonString(element)?.let { text ->
        val parts = text.split(' ')
        if (parts.all(::scopeShaped)) parts.toSet() else null
    }

/** Whether [text] is one scope token (RFC 6749 §3.3): visible ASCII but `"` and `\`, at least one. */
internal fun scopeShaped(text: String): Boolean = text.isNotEmpty() && text.all { it in SCOPE_CHARS }

/** The `error` of an OAuth error body, when it has the shape of a code. */
private fun errorCode(json: JsonObject): String? = jsonString(json["error"])?.takeIf { ERROR_CODE.matches(it) }

/** `Retry-After` in whole seconds, as milliseconds; `null` for anything else (an HTTP date too). */
private fun retryAfterMs(value: String?): Long? = value?.takeIf { RETRY_SECONDS.matches(it) }?.toLong()?.times(MS_PER_S)

/** The most characters of a token the client keeps. */
internal const val MAX_TOKEN_LENGTH: Int = 16 * 1024

/** The shortest and the longest access token lifetime the client takes, in seconds. */
internal const val MIN_LIFETIME_S: Long = 60
internal const val MAX_LIFETIME_S: Long = 86_400

private val VISIBLE: Set<Char> = ('!'..'~').toSet()
private val SCOPE_CHARS: Set<Char> = VISIBLE - setOf('"', '\\')
private val CLIENT_ERRORS = 400..499
private const val SERVER_ERRORS = 500
private val ERROR_CODE = Regex("[a-z0-9_.]{1,64}")
private val RETRY_SECONDS = Regex("[0-9]{1,9}")

/** Milliseconds in a second. */
internal const val MS_PER_S: Long = 1000
