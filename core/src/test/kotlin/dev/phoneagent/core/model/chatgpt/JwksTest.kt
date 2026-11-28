package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger
import java.net.InetAddress
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** [signingKeys] (which keys and documents are taken) and [JwksCache] (when it fetches). */
@Suppress("InjectDispatcher") // Real sockets: blocking OkHttp calls need the I/O dispatcher production uses.
class JwksTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }

    @AfterEach
    fun closeServer() = server.close()

    private fun keys(text: String) = signingKeys(text.toByteArray(Charsets.UTF_8))

    /** A JWK with modulus [n] and exponent [e] as given, not a real key pair. */
    private fun raw(
        kid: String,
        n: BigInteger,
        e: BigInteger = BigInteger.valueOf(65537),
    ) = """{"kty":"RSA","kid":"$kid","n":"${b64(n)}","e":"${b64(e)}"}"""

    @Test
    fun `usable RSA keys are kept by kid`() {
        val found = checkNotNull(keys(jwks(A.jwk(), B.jwk(), A2.jwk())))
        assertEquals(setOf("a", "b", "a2"), found.keys)
        assertEquals(A.public.modulus, found["a"]?.modulus)
        val bare = """{"kty":"RSA","kid":"bare","n":"${b64(A.public.modulus)}","e":"AQAB"}"""
        val verify = A.jwk(""","key_ops":["verify"]""").replace("\"kid\":\"a\"", "\"kid\":\"ops\"")
        assertEquals(setOf("bare", "ops"), keys(jwks(bare, verify))?.keys, "use, alg and key_ops may be absent")
        assertEquals(emptyMap<String, Any>(), keys("""{"keys":[]}"""))
    }

    @Test
    fun `keys of another kind or use, or without a kid, are left out`() {
        fun variant(
            kid: String,
            from: String,
            to: String,
        ) = A.jwk().replace("\"kid\":\"a\"", "\"kid\":\"$kid\"").replace(from, to)
        val unusable =
            listOf(
                variant("ec", "\"kty\":\"RSA\"", "\"kty\":\"EC\""),
                variant("enc", "\"use\":\"sig\"", "\"use\":\"enc\""),
                variant("usenull", "\"use\":\"sig\"", "\"use\":null"),
                variant("rs512", "\"alg\":\"RS256\"", "\"alg\":\"RS512\""),
                variant("none", "\"alg\":\"RS256\"", "\"alg\":\"none\""),
                variant("sign", "\"alg\":\"RS256\"", "\"alg\":\"RS256\",\"key_ops\":[\"sign\"]"),
                variant("opsnull", "\"alg\":\"RS256\"", "\"alg\":\"RS256\",\"key_ops\":null"),
                // Nimbus refuses a key whose use and key_ops disagree.
                variant("mixed", "\"alg\":\"RS256\"", "\"alg\":\"RS256\",\"key_ops\":[\"verify\",\"encrypt\"]"),
                variant("opsstring", "\"alg\":\"RS256\"", "\"alg\":\"RS256\",\"key_ops\":\"verify\""),
                variant("nstring", "\"n\":\"", "\"n\":5,\"x\":\""),
                A.jwk().replace("\"kid\":\"a\",", ""),
                A.jwk().replace("\"kid\":\"a\"", "\"kid\":\"\""),
                A.jwk().replace("\"kid\":\"a\"", "\"kid\":7"),
            )
        assertEquals(setOf("b"), keys(jwks(*unusable.toTypedArray(), B.jwk()))?.keys)
    }

    @Test
    fun `the modulus must be 2048 to 4096 bits and the exponent odd, 3 to 2^32`() {
        val two = BigInteger.TWO
        val sized =
            listOf(
                raw("m0", BigInteger.ZERO),
                raw("m2047", two.pow(2046) + BigInteger.ONE),
                raw("m2048", two.pow(2047) + BigInteger.ONE),
                raw("m4096", two.pow(4095) + BigInteger.ONE),
                raw("m4097", two.pow(4096) + BigInteger.ONE),
                raw("e1", A.public.modulus, BigInteger.ONE),
                raw("e3", A.public.modulus, BigInteger.valueOf(3)),
                raw("e2", A.public.modulus, BigInteger.valueOf(65536)),
                raw("emax", A.public.modulus, two.pow(32) - BigInteger.ONE),
                raw("eover", A.public.modulus, two.pow(32) + BigInteger.ONE),
            )
        assertEquals(setOf("m2048", "m4096", "e3", "emax"), keys(jwks(*sized.toTypedArray()))?.keys)
    }

    @Test
    fun `an exponent below 3 or even is refused even where the platform would build the key`() {
        val sized = listOf(1L, 2L, 3L, 4L).map { sized(PlainRsaKey(A.public.modulus, BigInteger.valueOf(it))) }
        assertEquals(listOf(false, false, true, false), sized)
    }

    @Test
    fun `a document with one kid twice, too many keys, or not strictly a key set is refused whole`() {
        val ec = """{"kty":"EC","kid":"a","crv":"P-256","x":"AA","y":"AA"}"""
        val refused =
            listOf(
                jwks(A.jwk(), A.jwk()),
                jwks(A.jwk(), ec),
                jwks(*Array(MAX_KEYS + 1) { raw("k$it", A.public.modulus) }),
                jwks(A.jwk(), "1"),
                jwks(A.jwk(), "null"),
                """{"keys":{}}""",
                """{"other":[]}""",
                jwks(A.jwk().replace("\"use\":\"sig\"", "\"use\":\"sig\",\"use\":\"sig\"")),
                jwks(A.jwk()) + "x",
            )
        assertEquals(emptyList<String>(), refused.filter { keys(it) != null }.map { it.take(60) })
        assertEquals(MAX_KEYS, keys(jwks(*Array(MAX_KEYS) { raw("k$it", A.public.modulus) }))?.size)
    }

    @Test
    fun `fetched keys are kept for an hour, and a kid not among them fetches again at most once a minute`() =
        runBlocking {
            withTimeout(30.seconds) {
                val time = TestTimeSource()
                val cache =
                    JwksCache(
                        AuthHttp(Dispatchers.IO),
                        "http://127.0.0.1:${server.port}/.well-known/jwks.json".toHttpUrl(),
                        time,
                    )
                server.enqueue(MockResponse.Builder().body(jwks(A.jwk())).build())
                assertEquals(A.public.modulus, cache.found("a")?.modulus)
                assertEquals("/.well-known/jwks.json", server.takeRequest(5, TimeUnit.SECONDS)?.url?.encodedPath)
                time += 59.seconds
                assertNotNull(cache.found("a"))
                assertEquals(KeyLookup.Unavailable, cache.key("b"), "not within a minute of the last fetch")
                assertEquals(1, server.requestCount)
                time += 1.seconds
                server.enqueue(MockResponse.Builder().body(jwks(A.jwk(), B.jwk())).build())
                assertEquals(B.public.modulus, cache.found("b")?.modulus, "a rotated key is fetched")
                assertEquals(2, server.requestCount)
                time += 59.minutes
                assertNotNull(cache.found("a"), "kept")
                assertEquals(2, server.requestCount)
                time += 1.minutes
                server.enqueue(MockResponse.Builder().body(jwks(B.jwk())).build())
                assertEquals(KeyLookup.Missing, cache.key("a"), "an hour on, the keys are fetched again and a is gone")
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun `a failed or refused fetch gives no key and keeps what is still fresh`() =
        runBlocking {
            withTimeout(30.seconds) {
                val time = TestTimeSource()
                val cache =
                    JwksCache(AuthHttp(Dispatchers.IO), "http://127.0.0.1:${server.port}/jwks".toHttpUrl(), time)
                server.enqueue(MockResponse.Builder().code(500).build())
                assertEquals(KeyLookup.Unavailable, cache.key("a"))
                time += 1.minutes
                server.enqueue(MockResponse.Builder().body(jwks(A.jwk(), A.jwk())).build())
                assertEquals(KeyLookup.Unavailable, cache.key("a"), "a refused document")
                time += 1.minutes
                server.enqueue(MockResponse.Builder().body(jwks(A.jwk())).build())
                assertNotNull(cache.found("a"))
                time += 1.minutes
                server.enqueue(MockResponse.Builder().code(500).build())
                assertEquals(KeyLookup.Unavailable, cache.key("b"))
                assertNotNull(cache.found("a"), "still fresh")
                assertEquals(4, server.requestCount)
            }
        }

    @Test
    fun `a failed fetch also counts for the least time between fetches`() =
        runBlocking {
            withTimeout(30.seconds) {
                val time = TestTimeSource()
                val cache =
                    JwksCache(AuthHttp(Dispatchers.IO), "http://127.0.0.1:${server.port}/jwks".toHttpUrl(), time)
                server.enqueue(MockResponse.Builder().code(503).build())
                assertEquals(KeyLookup.Unavailable, cache.key("a"))
                assertEquals(1, server.requestCount)
                time += 59.seconds
                server.enqueue(MockResponse.Builder().body(jwks(A.jwk())).build())
                assertEquals(KeyLookup.Unavailable, cache.key("a"), "not within a minute of the failed fetch")
                assertEquals(1, server.requestCount)
                time += 1.seconds
                assertNotNull(cache.found("a"))
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun `callers waiting on one unknown kid share one fetch`() =
        runBlocking {
            withTimeout(30.seconds) {
                val lock = WatchedMutex()
                val cache =
                    JwksCache(
                        AuthHttp(Dispatchers.IO),
                        "http://127.0.0.1:${server.port}/jwks".toHttpUrl(),
                        TestTimeSource(),
                        lock = lock,
                    )
                val answer = CountDownLatch(1)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            answer.await(10, TimeUnit.SECONDS)
                            return MockResponse.Builder().body(jwks(A.jwk())).build()
                        }
                    }
                // Each caller runs here till it waits: the first on its fetch, the others on the lock it holds.
                val callers =
                    List(4) { caller ->
                        async(start = CoroutineStart.UNDISPATCHED) { cache.key(if (caller == 0) "a" else "missing") }
                    }
                try {
                    assertEquals(3, lock.waited.get(), "three callers wait inside the cache while the fetch is out")
                } finally {
                    answer.countDown()
                }
                val found = callers.awaitAll()
                assertEquals(1, server.requestCount)
                assertInstanceOf(KeyLookup.Found::class.java, found[0])
                assertEquals(emptyList<KeyLookup>(), found.drop(1).filterIsInstance<KeyLookup.Found>())
            }
        }

    @Test
    fun `a kid the keys fetched for it lack is missing, keys that cannot be had are unavailable`() =
        runBlocking {
            withTimeout(30.seconds) {
                val time = TestTimeSource()
                val cache =
                    JwksCache(AuthHttp(Dispatchers.IO), "http://127.0.0.1:${server.port}/jwks".toHttpUrl(), time)
                server.enqueue(MockResponse.Builder().body(jwks(A.jwk())).build())
                assertEquals(KeyLookup.Missing, cache.key("b"), "fetched for this lookup, without b")
                assertEquals(KeyLookup.Unavailable, cache.key("b"), "within a minute of that fetch")
                assertEquals(1, server.requestCount)
                time += 1.hours
                server.enqueue(MockResponse.Builder().code(500).build())
                assertEquals(KeyLookup.Unavailable, cache.key("a"), "keys past their hour are not used")
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun `limits are checked`() {
        assertEquals(1.hours, JwksLimits().maxAge)
        assertEquals(60.seconds, JwksLimits().fetchGap)
        assertThrows<IllegalArgumentException> { JwksLimits(maxAge = 0.seconds) }
        assertThrows<IllegalArgumentException> { JwksLimits(fetchGap = (-1).seconds) }
    }

    /** The key [key] found for [kid], or `null` when it found none. */
    private suspend fun JwksCache.found(kid: String): RSAPublicKey? = (key(kid) as? KeyLookup.Found)?.key

    private companion object {
        val A = TestKey("a")
        val A2 = TestKey("a2")
        val B = TestKey("b")
    }
}

/** An RSA public key with any numbers, as a platform that checks nothing would build it. */
private class PlainRsaKey(
    private val n: BigInteger,
    private val e: BigInteger,
) : RSAPublicKey {
    override fun getModulus(): BigInteger = n

    override fun getPublicExponent(): BigInteger = e

    override fun getAlgorithm(): String = "RSA"

    override fun getFormat(): String? = null

    override fun getEncoded(): ByteArray? = null
}

/** A mutex that counts the lockers that found it held and waited. */
private class WatchedMutex(
    private val inner: Mutex = Mutex(),
) : Mutex by inner {
    val waited = AtomicInteger()

    override suspend fun lock(owner: Any?) {
        if (!inner.tryLock(owner)) {
            waited.incrementAndGet()
            inner.lock(owner)
        }
    }
}
