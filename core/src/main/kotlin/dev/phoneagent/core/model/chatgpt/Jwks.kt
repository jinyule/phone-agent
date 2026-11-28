package dev.phoneagent.core.model.chatgpt

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.jwk.RSAKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import java.math.BigInteger
import java.security.interfaces.RSAPublicKey
import java.text.ParseException
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The issuer's ID token signing keys, by `kid`, from a JWKS document, or `null` when
 * the document is refused as a whole: not a strict JSON object ([strictObject]), `keys` not an
 * array of at most [MAX_KEYS] objects, or one `kid` on two keys (nimbus would keep both). Of the
 * keys, only usable ones are kept: `kty` RSA; a non-empty `kid`; `use` absent or `sig`; `key_ops`
 * absent or holding `verify`; `alg` absent or RS256; a modulus of [MIN_MODULUS_BITS]..
 * [MAX_MODULUS_BITS] bits and an odd public exponent of 3..2^32, as nimbus reads them.
 */
internal fun signingKeys(bytes: ByteArray): Map<String, RSAPublicKey>? {
    val entries = (strictObject(bytes)?.get("keys") as? JsonArray)?.takeIf { it.size <= MAX_KEYS }
    val keys = entries?.map { it as? JsonObject }?.takeIf { null !in it }?.filterNotNull()
    return keys?.takeIf(::distinctKids)?.mapNotNull(::usable)?.toMap()
}

private fun distinctKids(keys: List<JsonObject>): Boolean {
    val kids = keys.mapNotNull { jsonString(it["kid"]) }
    return kids.size == kids.toSet().size
}

private fun usable(key: JsonObject): Pair<String, RSAPublicKey>? {
    val kid = jsonString(key["kid"])?.takeIf { it.isNotEmpty() && fits(key) }
    return kid?.let { named -> rsa(key)?.takeIf(::sized)?.let { named to it } }
}

private fun fits(key: JsonObject): Boolean {
    val ops = key["key_ops"]
    return jsonString(key["kty"]) == "RSA" &&
        optional(key["use"], "sig") &&
        optional(key["alg"], "RS256") &&
        (ops == null || (ops as? JsonArray)?.any { jsonString(it) == "verify" } == true)
}

/** Whether [element] is absent or the string [wanted]. */
private fun optional(
    element: JsonElement?,
    wanted: String,
): Boolean = element == null || jsonString(element) == wanted

/** [key]'s public part as nimbus parses it, or `null` when nimbus refuses it. */
private fun rsa(key: JsonObject): RSAPublicKey? =
    try {
        RSAKey.parse(key.toString()).toRSAPublicKey()
    } catch (ignoredUnparsable: ParseException) {
        // A key nimbus cannot read is not usable; the rest of the set still is.
        null
    } catch (ignoredInvalid: JOSEException) {
        // Its numbers do not make an RSA key.
        null
    }

/** Whether [key]'s modulus and exponent are in the bounds [signingKeys] keeps. */
internal fun sized(key: RSAPublicKey): Boolean {
    val exponent = key.publicExponent
    return key.modulus.bitLength() in MIN_MODULUS_BITS..MAX_MODULUS_BITS &&
        exponent.testBit(0) &&
        exponent >= MIN_EXPONENT &&
        exponent <= MAX_EXPONENT
}

/** What [KeySource.key] found for a `kid`. */
internal sealed interface KeyLookup {
    /** The usable [key] of that `kid`. */
    class Found(
        val key: RSAPublicKey,
    ) : KeyLookup

    /** No keys can be had now to look in: the token cannot be checked, which is not a refusal. */
    data object Unavailable : KeyLookup

    /** The keys fetched for this lookup have no usable key of that `kid`. */
    data object Missing : KeyLookup
}

/** Where ID token signing keys come from, by `kid`. */
internal fun interface KeySource {
    /** The usable key named [kid], or why there is none. */
    suspend fun key(kid: String): KeyLookup
}

/** How long fetched keys are used, and the least time between two fetches. */
internal class JwksLimits(
    val maxAge: Duration = 1.hours,
    val fetchGap: Duration = 60.seconds,
) {
    init {
        require(maxAge.isPositive() && fetchGap.isPositive()) { "JWKS limits must be positive" }
    }
}

/**
 * The signing keys of [url], kept in memory for [JwksLimits.maxAge] and never used past it. A `kid`
 * not among them fetches the document again, once for every caller waiting meanwhile, and not
 * within [JwksLimits.fetchGap] of the last fetch: then, and when a fetch fails or its document is
 * refused, the keys are [KeyLookup.Unavailable]; a document fetched for the lookup without that
 * `kid` makes it [KeyLookup.Missing]. A failed fetch drops nothing that is still fresh. Every
 * lookup holds [lock], so callers wait on it while one of them fetches.
 */
internal class JwksCache(
    private val http: AuthHttp,
    private val url: HttpUrl,
    private val time: TimeSource.WithComparableMarks,
    private val limits: JwksLimits = JwksLimits(),
    private val lock: Mutex = Mutex(),
) : KeySource {
    private var keys: Map<String, RSAPublicKey> = emptyMap()
    private var fetchedAt: ComparableTimeMark? = null
    private var triedAt: ComparableTimeMark? = null

    override suspend fun key(kid: String): KeyLookup =
        lock.withLock {
            fresh()[kid]?.let { KeyLookup.Found(it) } ?: lookedUp(kid)
        }

    private suspend fun lookedUp(kid: String): KeyLookup {
        val got = fetched() ?: return KeyLookup.Unavailable
        return got[kid]?.let { KeyLookup.Found(it) } ?: KeyLookup.Missing
    }

    private fun fresh(): Map<String, RSAPublicKey> =
        if (fetchedAt?.let { it.elapsedNow() < limits.maxAge } == true) keys else emptyMap()

    private suspend fun fetched(): Map<String, RSAPublicKey>? {
        val due = triedAt?.let { it.elapsedNow() >= limits.fetchGap } ?: true
        if (!due) return null
        triedAt = time.markNow()
        val got = http.get(url)?.let(::signingKeys)
        if (got != null) {
            keys = got
            fetchedAt = triedAt
        }
        return got
    }
}

/** The most keys a JWKS document may hold. */
internal const val MAX_KEYS: Int = 16

private const val MIN_MODULUS_BITS = 2048
private const val MAX_MODULUS_BITS = 4096
private val MIN_EXPONENT = BigInteger.valueOf(3)
private val MAX_EXPONENT = BigInteger.ONE.shiftLeft(32)
