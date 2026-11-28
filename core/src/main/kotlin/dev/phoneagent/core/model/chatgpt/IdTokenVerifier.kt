package dev.phoneagent.core.model.chatgpt

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.util.Base64URL
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.security.MessageDigest
import java.text.ParseException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What an ID token is checked against. A code exchange binds it to the attempt's
 * [Exchange.nonce]. A refresh may bring no ID token; one it brings must be the registration's:
 * same subject, and, when it carries a nonce or an `auth_time`, the ones of the sign-in the
 * registration holds.
 */
internal sealed interface IdTokenContext {
    /** Whom the token must be for: its only audience, and its `azp` when it has one. */
    val clientId: ClientId

    /** The ID token of a code exchange: its nonce must be [nonce]. */
    class Exchange(
        override val clientId: ClientId,
        val nonce: String,
    ) : IdTokenContext

    /** An ID token a refresh brought, for the registration of [subject] signed in with [nonce] at [authTime]. */
    class Refresh(
        override val clientId: ClientId,
        val subject: String,
        val nonce: String,
        val authTime: Long?,
    ) : IdTokenContext
}

/**
 * The claims of an ID token that passed [IdTokenVerifier.verify]. [email] is a non-empty `email`
 * claim; [emailVerified] is `true` only with one and an `email_verified` of the JSON boolean `true`
 * (token sharing docs, "Email availability and verification"): neither ever refuses a token.
 */
internal class IdClaims(
    val subject: String,
    val nonce: String?,
    val authTime: Long?,
    val email: String?,
    val emailVerified: Boolean,
) {
    override fun toString(): String = "IdClaims(***)"
}

/** Why an ID token was refused: fixed names, nothing of the token. */
internal enum class IdTokenProblem {
    /** Not three canonical base64url segments of strict JSON, or too long. */
    FORM,

    /** A header that is not exactly RS256 with a `kid`, or that names a trust source or extension. */
    HEADER,

    /** The keys fetched to look for the token's `kid` have no usable key of it ([KeyLookup.Missing]). */
    KEY,

    /** The signature does not verify. */
    SIGNATURE,

    /** `iss` is not the issuer. */
    ISSUER,

    /** `aud` is not this client alone, or `azp` names another. */
    AUDIENCE,

    /** `exp`, `iat`, `nbf` or `auth_time` missing where required, out of range, or not fitting now. */
    TIME,

    /** `sub` missing, empty, too long, or not the registration's. */
    SUBJECT,

    /** `nonce` missing on an exchange, or not the one it must be. */
    NONCE,

    /** `sid` present but not a non-blank string, or `at_hash` present but not the access token's. */
    CLAIM,
}

/** What [IdTokenVerifier.verify] found. */
internal sealed interface IdTokenCheck {
    /** The token holds; its [claims]. */
    class Valid(
        val claims: IdClaims,
    ) : IdTokenCheck

    /** The token is refused for [problem]. */
    class Invalid(
        val problem: IdTokenProblem,
    ) : IdTokenCheck

    /**
     * The token could not be checked now: its keys could not be had ([KeyLookup.Unavailable]), or
     * the check ran out of time. It neither holds nor is refused.
     */
    data object Unchecked : IdTokenCheck
}

/** Checks an ID token ([IdTokenVerifier]); a port so the session coordinator can be tested alone. */
internal fun interface IdTokenChecker {
    /** Checks [token], which came with [accessToken] (for `at_hash`), in [context] at [nowS] (Unix seconds). */
    suspend fun verify(
        token: String,
        accessToken: String,
        context: IdTokenContext,
        nowS: Long,
    ): IdTokenCheck
}

/** The leeway of every time check of an ID token against the device's clock: whole seconds, 0 to [MAX_SKEW]. */
internal class IdTokenLimits(
    val skew: Duration = 5.seconds,
) {
    init {
        require(skew.inWholeSeconds.seconds == skew && !skew.isNegative() && skew <= MAX_SKEW) {
            "the ID token time leeway must be whole seconds, 0 to $MAX_SKEW"
        }
    }
}

/** The longest [IdTokenLimits.skew]. */
internal val MAX_SKEW: Duration = 5.minutes

/**
 * Checks ID tokens of [issuer]: the compact form, the header, the RS256 signature with a
 * key of [keys], and the claims against a [IdTokenContext] at [nowS] (Unix seconds), with the
 * leeway of [limits]; a token whose keys cannot be had now is [IdTokenCheck.Unchecked]. Nimbus
 * only verifies the signature; every other check is here.
 */
internal class IdTokenVerifier(
    private val issuer: String,
    limits: IdTokenLimits = IdTokenLimits(),
    private val keys: KeySource,
) : IdTokenChecker {
    private val skewS = limits.skew.inWholeSeconds

    override suspend fun verify(
        token: String,
        accessToken: String,
        context: IdTokenContext,
        nowS: Long,
    ): IdTokenCheck {
        val parts = compact(token) ?: return IdTokenCheck.Invalid(IdTokenProblem.FORM)
        return signedCheck(parts, accessToken, context, nowS)
    }

    private suspend fun signedCheck(
        parts: CompactJws,
        accessToken: String,
        context: IdTokenContext,
        nowS: Long,
    ): IdTokenCheck {
        val kid = kid(parts.header) ?: return IdTokenCheck.Invalid(IdTokenProblem.HEADER)
        val found = keys.key(kid)
        return when {
            found == KeyLookup.Unavailable -> IdTokenCheck.Unchecked
            found !is KeyLookup.Found -> IdTokenCheck.Invalid(IdTokenProblem.KEY)
            !signed(parts, found.key) -> IdTokenCheck.Invalid(IdTokenProblem.SIGNATURE)
            else -> claimsCheck(parts.payload, accessToken, context, nowS)
        }
    }

    private fun claimsCheck(
        payload: JsonObject,
        accessToken: String,
        context: IdTokenContext,
        nowS: Long,
    ): IdTokenCheck {
        val subject =
            jsonString(payload["sub"])?.takeIf {
                it.length in 1..MAX_SUBJECT && (context !is IdTokenContext.Refresh || it == context.subject)
            }
        val authTime = time(payload["auth_time"])
        return when {
            jsonString(payload["iss"]) != issuer -> IdTokenCheck.Invalid(IdTokenProblem.ISSUER)
            !audienceFits(payload, context.clientId.value) -> IdTokenCheck.Invalid(IdTokenProblem.AUDIENCE)
            !timesFit(payload, nowS, skewS, authTime, context) -> IdTokenCheck.Invalid(IdTokenProblem.TIME)
            subject == null -> IdTokenCheck.Invalid(IdTokenProblem.SUBJECT)
            !nonceFits(payload["nonce"], context) -> IdTokenCheck.Invalid(IdTokenProblem.NONCE)
            !claimsFit(payload, accessToken) -> IdTokenCheck.Invalid(IdTokenProblem.CLAIM)
            else -> IdTokenCheck.Valid(claims(payload, subject, authTime))
        }
    }
}

/**
 * The header's `kid` when the header is exactly RS256 with a `kid` and nothing that brings keys or
 * extensions, else `null`.
 */
private fun kid(header: JsonObject): String? {
    val typ = header["typ"]
    val plain = FORBIDDEN_HEADERS.none { it in header } && (typ == null || jsonString(typ) == "JWT")
    return jsonString(header["kid"])?.takeIf { plain && it.isNotEmpty() && jsonString(header["alg"]) == "RS256" }
}

private fun signed(
    parts: CompactJws,
    key: java.security.interfaces.RSAPublicKey,
): Boolean =
    try {
        val (header, payload, signature) = parts.encoded.map(::Base64URL)
        JWSObject(header, payload, signature).verify(RSASSAVerifier(key))
    } catch (ignoredUnparsable: ParseException) {
        // Nimbus refused a header the checks above took; refuse the token too.
        false
    } catch (ignoredUnverifiable: JOSEException) {
        // The verifier could not run with this key and algorithm.
        false
    }

private fun audienceFits(
    payload: JsonObject,
    clientId: String,
): Boolean {
    val aud = payload["aud"]
    val single = (aud as? JsonArray)?.singleOrNull() ?: aud
    val azp = payload["azp"]
    return jsonString(single) == clientId && (azp == null || jsonString(azp) == clientId)
}

/**
 * `exp` after now and `iat` not after now (with [skewS] seconds of leeway), `iat` not after `exp`;
 * `nbf` and `auth_time` well-formed when present, `nbf` not after now; on a refresh, an
 * `auth_time` equal to the registration's when both have one.
 */
private fun timesFit(
    payload: JsonObject,
    nowS: Long,
    skewS: Long,
    authTime: Long?,
    context: IdTokenContext,
): Boolean {
    val exp = time(payload["exp"])
    val iat = time(payload["iat"])
    val nbf = time(payload["nbf"])
    val nbfFits = if (payload["nbf"] == null) true else nbf != null && nbf <= nowS + skewS
    val authFits =
        when {
            payload["auth_time"] == null -> true
            authTime == null -> false
            else -> context !is IdTokenContext.Refresh || context.authTime == null || authTime == context.authTime
        }
    return exp != null && iat != null && nbfFits && authFits && exp > nowS - skewS && iat <= nowS + skewS &&
        iat <= exp
}

/** A NumericDate in 0..2^40, written as an integer. */
private fun time(element: JsonElement?): Long? = jsonInteger(element)?.takeIf { it in 0..MAX_TIME }

private fun nonceFits(
    nonce: JsonElement?,
    context: IdTokenContext,
): Boolean =
    when (context) {
        is IdTokenContext.Exchange -> {
            jsonString(nonce)?.let { constantTimeEquals(it, context.nonce) } == true
        }

        is IdTokenContext.Refresh -> {
            nonce == null ||
                jsonString(nonce)?.let { constantTimeEquals(it, context.nonce) } == true
        }
    }

private fun claimsFit(
    payload: JsonObject,
    accessToken: String,
): Boolean {
    val sid = payload["sid"]
    val atHash = payload["at_hash"]
    return (sid == null || jsonString(sid)?.isNotBlank() == true) &&
        (atHash == null || jsonString(atHash)?.let { constantTimeEquals(it, atHashOf(accessToken)) } == true)
}

private fun claims(
    payload: JsonObject,
    subject: String,
    authTime: Long?,
): IdClaims {
    val email = jsonString(payload["email"])?.takeIf { it.isNotEmpty() }
    val verified = (payload["email_verified"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    return IdClaims(
        subject = subject,
        nonce = jsonString(payload["nonce"]),
        authTime = authTime,
        email = email,
        emailVerified = email != null && verified == true,
    )
}

/** `at_hash` of [accessToken] (OIDC Core §3.1.3.6): the left half of its SHA-256, base64url. */
internal fun atHashOf(accessToken: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(accessToken.toByteArray(Charsets.US_ASCII))
    return BASE64URL.encodeToString(digest.copyOf(digest.size / 2))
}

private fun constantTimeEquals(
    a: String,
    b: String,
): Boolean = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/** The longest `sub` taken. */
internal const val MAX_SUBJECT: Int = 255

private const val MAX_TIME = 1L shl 40

/** Header members that bring their own keys, change how the token is read, or demand extensions. */
private val FORBIDDEN_HEADERS = listOf("crit", "jku", "jwk", "x5u", "x5c", "b64", "cty", "zip", "enc")
