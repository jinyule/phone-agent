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

/** Where ID token signing keys come from, by `kid`. */
internal fun interface KeySource {
    /** The usable key named [kid], or `null` when there is none to be had now. */
    suspend fun key(kid: String): RSAPublicKey?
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
 * The signing keys of [url], kept in memory for [JwksLimits.maxAge]. A `kid` not among them
 * fetches the document again, once for every caller waiting meanwhile, and not within
 * [JwksLimits.fetchGap] of the last fetch: then, and when a fetch fails or is refused, there is no
 * key. A failed fetch drops nothing that is still fresh.
 */
internal class JwksCache(
    private val http: AuthHttp,
    private val url: HttpUrl,
    private val time: TimeSource.WithComparableMarks,
    private val limits: JwksLimits = JwksLimits(),
) : KeySource {
    private val lock = Mutex()
    private var keys: Map<String, RSAPublicKey> = emptyMap()
    private var fetchedAt: ComparableTimeMark? = null
    private var triedAt: ComparableTimeMark? = null

    override suspend fun key(kid: String): RSAPublicKey? =
        lock.withLock {
            fresh()[kid] ?: fetched()?.get(kid)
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
