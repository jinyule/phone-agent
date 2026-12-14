package dev.phoneagent.core.model.chatgpt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer

/** Why a registration needs signing in again. */
public enum class SignInReason {
    /** The server said the refresh token can no longer be used (one of the six refresh error codes). */
    EXPIRED,

    /** A refresh may have reached the server and what it did is not known: its tokens were set aside. */
    UNCERTAIN,
}

/**
 * Who signed in, and with which client: what outlives the tokens. Times in Unix seconds or
 * milliseconds as named. [planNoticeShown]: the first-use notice of plan use was shown for it.
 */
@Suppress("LongParameterList") // The registration's fields as saved, named at the call sites that build one.
internal class Registration(
    val issuer: String,
    val clientId: ClientId,
    val subject: String,
    val email: String?,
    val emailVerified: Boolean,
    val nonce: String,
    val authTime: Long?,
    val createdAtMs: Long,
    val planNoticeShown: Boolean = false,
) {
    override fun toString(): String = "Registration(clientId=$clientId)"
}

/** The tokens of one grant. [expiresAtMs] and [issuedAtMs] are on the device's clock. */
internal class TokenSet(
    val accessToken: String,
    val refreshToken: String,
    val idToken: String?,
    val expiresAtMs: Long,
    val issuedAtMs: Long,
    val scopes: Set<String>,
) {
    /** Whether the grant includes plan use. */
    val plan: Boolean get() = ChatGptEndpoints.PLAN_SCOPE in scopes

    override fun toString(): String = "TokenSet(***)"
}

/**
 * One registration's record in the vault: its [registration] and, by state, what
 * else it holds. `toString` shows the state and the client id, never a token.
 */
internal sealed class SessionRecord(
    val registration: Registration,
) {
    /** Signed in with [tokens]; Bearer goes out only when they include plan use. */
    class SignedIn(
        registration: Registration,
        val tokens: TokenSet,
    ) : SessionRecord(registration) {
        /**
         * Whether this record fits the vault whichever state holds its tokens: as it is, and as the
         * refresh marker ([Refreshing]) a renewal writes first, at most [MAX_SESSION_RECORD_BYTES]
         * each.
         */
        fun fits(): Boolean =
            encoded().size <= MAX_SESSION_RECORD_BYTES &&
                Refreshing(registration, tokens).encoded().size <= MAX_SESSION_RECORD_BYTES
    }

    /**
     * A refresh of [tokens] was about to be sent. Read back after a restart, what it did is not
     * known: the tokens are set aside, never used again.
     */
    class Refreshing(
        registration: Registration,
        val tokens: TokenSet,
    ) : SessionRecord(registration)

    /** No tokens, for [reason]; signing in again with the same client id is the way back. */
    class NeedsSignIn(
        registration: Registration,
        val reason: SignInReason,
    ) : SessionRecord(registration)

    /** Signing out: no token goes out; [revocable] is the refresh token to revoke, when one is certainly the latest. */
    class SigningOut(
        registration: Registration,
        val revocable: String?,
    ) : SessionRecord(registration)

    /** Signed out; [revoked] when the server confirmed the revocation. */
    class SignedOut(
        registration: Registration,
        val revoked: Boolean,
    ) : SessionRecord(registration)

    override fun toString(): String = "${javaClass.simpleName}($registration)"
}

/** The record as bytes for the vault: JSON, [RECORD_VERSION], every member written, `null`s too. */
internal fun SessionRecord.encoded(): ByteArray =
    RECORD_JSON.encodeToString(serializer<Stored>(), stored()).toByteArray(Charsets.UTF_8)

/**
 * [bytes] read back as a record, or `null` when they are not one this version wrote: strict JSON
 * ([strictObject]), [RECORD_VERSION], every member there with its type, a valid client id and
 * subject, tokens shaped as a token response gives them that expire after they were issued, and
 * what the state needs.
 */
internal fun decodedRecord(bytes: ByteArray): SessionRecord? =
    strictObject(bytes)?.let(::storedOrNull)?.takeIf { it.version == RECORD_VERSION }?.let(::recordOrNull)

private fun storedOrNull(json: JsonObject): Stored? =
    try {
        json.takeIf { typed(it, serializer<Stored>().descriptor) }?.let {
            RECORD_JSON.decodeFromJsonElement(serializer<Stored>(), it)
        }
    } catch (ignoredMismatch: SerializationException) {
        // A member of the wrong type, a missing one or an unknown one: not a record this version wrote.
        null
    } catch (ignoredBadValue: IllegalArgumentException) {
        // A value its type refuses, such as an unknown state.
        null
    }

/**
 * Whether [element] and everything in it has the JSON type [descriptor] gives it, with no member
 * [descriptor] does not name. kotlinx reads `"1"` as a number, `"true"` as a boolean and `1e0` as
 * an integer; the record format writes none of them.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun typed(
    element: JsonElement,
    descriptor: SerialDescriptor,
): Boolean =
    when (element) {
        JsonNull -> {
            descriptor.isNullable
        }

        is JsonPrimitive -> {
            typedPrimitive(element, descriptor.kind)
        }

        is JsonObject -> {
            descriptor.kind == StructureKind.CLASS &&
                element.all { (name, value) -> typedMember(name, value, descriptor) }
        }

        is JsonArray -> {
            descriptor.kind == StructureKind.LIST && element.all { typed(it, descriptor.getElementDescriptor(0)) }
        }
    }

@OptIn(ExperimentalSerializationApi::class)
private fun typedMember(
    name: String,
    value: JsonElement,
    descriptor: SerialDescriptor,
): Boolean {
    val index = descriptor.getElementIndex(name)
    return index >= 0 && typed(value, descriptor.getElementDescriptor(index))
}

@OptIn(ExperimentalSerializationApi::class)
private fun typedPrimitive(
    primitive: JsonPrimitive,
    kind: SerialKind,
): Boolean =
    when {
        kind == PrimitiveKind.STRING || kind == SerialKind.ENUM -> primitive.isString
        kind == PrimitiveKind.BOOLEAN -> !primitive.isString
        kind == PrimitiveKind.INT || kind == PrimitiveKind.LONG -> jsonInteger(primitive) != null
        else -> false
    }

private fun recordOrNull(stored: Stored): SessionRecord? {
    // The tokens must have the shapes a token response gives them.
    val shaped = { tokens: StoredTokens ->
        tokenShaped(tokens.access) && tokenShaped(tokens.refresh) &&
            (tokens.id == null || tokenShaped(tokens.id)) && tokens.scopes.all(::scopeShaped)
    }
    val registration =
        ClientId.parse(stored.clientId)?.takeIf { stored.subject.length in 1..MAX_SUBJECT }?.let {
            with(stored) {
                Registration(issuer, it, subject, email, emailVerified, nonce, authTime, createdAtMs, planNoticeShown)
            }
        }
    val tokens =
        stored.tokens?.takeIf { it.expiresAtMs > it.issuedAtMs && shaped(it) }?.let {
            TokenSet(it.access, it.refresh, it.id, it.expiresAtMs, it.issuedAtMs, it.scopes.toSet())
        }
    return registration?.let { record(stored, it, tokens) }
}

/**
 * What [stored] describes when it holds what its state needs; members its state does not use are
 * not read. A sign-out's refresh token to revoke, when it names one, has a token's shape too.
 */
private fun record(
    stored: Stored,
    registration: Registration,
    tokens: TokenSet?,
): SessionRecord? =
    when (stored.state) {
        STATE_SIGNED_IN -> {
            tokens?.let { SessionRecord.SignedIn(registration, it) }
        }

        STATE_REFRESHING -> {
            tokens?.let { SessionRecord.Refreshing(registration, it) }
        }

        STATE_NEEDS_SIGN_IN -> {
            stored.reason?.let { SessionRecord.NeedsSignIn(registration, it) }
        }

        STATE_SIGNING_OUT -> {
            SessionRecord.SigningOut(registration, stored.revocable).takeIf {
                it.revocable == null || tokenShaped(it.revocable)
            }
        }

        STATE_SIGNED_OUT -> {
            stored.revoked?.let { SessionRecord.SignedOut(registration, it) }
        }

        else -> {
            null
        }
    }

private fun SessionRecord.stored(): Stored {
    val tokens =
        when (this) {
            is SessionRecord.SignedIn -> tokens
            is SessionRecord.Refreshing -> tokens
            is SessionRecord.NeedsSignIn, is SessionRecord.SigningOut, is SessionRecord.SignedOut -> null
        }
    return Stored(
        version = RECORD_VERSION,
        state = stateName(),
        issuer = registration.issuer,
        clientId = registration.clientId.value,
        subject = registration.subject,
        email = registration.email,
        emailVerified = registration.emailVerified,
        nonce = registration.nonce,
        authTime = registration.authTime,
        createdAtMs = registration.createdAtMs,
        planNoticeShown = registration.planNoticeShown,
        tokens = tokens?.let(::storedTokens),
        revocable = (this as? SessionRecord.SigningOut)?.revocable,
        reason = (this as? SessionRecord.NeedsSignIn)?.reason,
        revoked = (this as? SessionRecord.SignedOut)?.revoked,
    )
}

private fun storedTokens(tokens: TokenSet): StoredTokens =
    with(tokens) { StoredTokens(accessToken, refreshToken, idToken, expiresAtMs, issuedAtMs, scopes.sorted()) }

private fun SessionRecord.stateName(): String =
    when (this) {
        is SessionRecord.SignedIn -> STATE_SIGNED_IN
        is SessionRecord.Refreshing -> STATE_REFRESHING
        is SessionRecord.NeedsSignIn -> STATE_NEEDS_SIGN_IN
        is SessionRecord.SigningOut -> STATE_SIGNING_OUT
        is SessionRecord.SignedOut -> STATE_SIGNED_OUT
    }

/** The record's JSON form. */
@Serializable
@Suppress("LongParameterList") // One parameter per JSON member: the format is flat.
private class Stored(
    val version: Int,
    val state: String,
    val issuer: String,
    @SerialName("client_id") val clientId: String,
    val subject: String,
    val email: String?,
    @SerialName("email_verified") val emailVerified: Boolean,
    val nonce: String,
    @SerialName("auth_time") val authTime: Long?,
    @SerialName("created_at_ms") val createdAtMs: Long,
    @SerialName("plan_notice_shown") val planNoticeShown: Boolean,
    val tokens: StoredTokens?,
    val revocable: String?,
    val reason: SignInReason?,
    val revoked: Boolean?,
)

@Serializable
private class StoredTokens(
    val access: String,
    val refresh: String,
    val id: String?,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
    @SerialName("issued_at_ms") val issuedAtMs: Long,
    val scopes: List<String>,
)

/** The version of the record format [encoded] writes and [decodedRecord] reads. */
internal const val RECORD_VERSION: Int = 1

private const val STATE_SIGNED_IN = "signed_in"
private const val STATE_REFRESHING = "refreshing"
private const val STATE_NEEDS_SIGN_IN = "needs_sign_in"
private const val STATE_SIGNING_OUT = "signing_out"
private const val STATE_SIGNED_OUT = "signed_out"

private val RECORD_JSON = Json { explicitNulls = true }
