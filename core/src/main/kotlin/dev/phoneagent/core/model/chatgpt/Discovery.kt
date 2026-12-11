package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

/** Where refresh tokens are revoked ([Discovery]); a port so the session coordinator can be tested alone. */
internal fun interface RevocationLookup {
    /** The revocation endpoint, or `null` when it cannot be had acceptably now. */
    suspend fun revocationEndpoint(): HttpUrl?
}

/**
 * The revocation endpoint, read from OpenID discovery at [ChatGptEndpoints.discovery]
 * and kept in memory for [maxAge]. The document must name [ChatGptEndpoints.issuer] exactly, and
 * the endpoint must be on the issuer's origin, without user info, query or fragment. A failed or
 * refused fetch keeps nothing: sign-out then ends locally, unconfirmed.
 */
internal class Discovery(
    private val http: AuthHttp,
    private val endpoints: ChatGptEndpoints,
    private val time: TimeSource.WithComparableMarks,
    private val maxAge: Duration = 24.hours,
) : RevocationLookup {
    private val lock = Mutex()
    private var revocation: HttpUrl? = null
    private var fetchedAt: ComparableTimeMark? = null

    override suspend fun revocationEndpoint(): HttpUrl? =
        lock.withLock {
            val fresh = fetchedAt?.let { it.elapsedNow() < maxAge } == true
            if (fresh) revocation else fetched()
        }

    private suspend fun fetched(): HttpUrl? {
        val url = http.get(endpoints.discovery)?.let(::strictObject)?.let(::revocationIn)
        if (url != null) {
            revocation = url
            fetchedAt = time.markNow()
        }
        return url
    }

    private fun revocationIn(document: JsonObject): HttpUrl? {
        val issuer = jsonString(document["issuer"])
        val url = jsonString(document["revocation_endpoint"])?.toHttpUrlOrNull()
        val origin = endpoints.origin
        val fits =
            url != null &&
                issuer == endpoints.issuer &&
                url.scheme == origin.scheme &&
                url.host == origin.host &&
                url.port == origin.port &&
                url.username.isEmpty() &&
                url.password.isEmpty() &&
                url.query == null &&
                url.fragment == null
        return if (fits) url else null
    }
}
