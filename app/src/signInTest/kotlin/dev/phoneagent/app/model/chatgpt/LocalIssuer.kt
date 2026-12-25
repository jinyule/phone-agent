package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.core.model.chatgpt.BrowserOpener
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.testing.chatGptAt
import dev.phoneagent.core.testing.idTokenAtHash
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private const val LOOPBACK = "127.0.0.1"
private const val CLIENT = "oaiapp_test-client"
private const val KID = "test-kid"
private const val KEY_BITS = 2048
private const val TIMEOUT_MS = 10_000
private const val MS_PER_S = 1000L
private const val HOUR_S = 3600
private const val OK = 200
private const val FOUND = 302
private const val BAD_REQUEST = 400
private const val NOT_FOUND = 404

/**
 * A sign-in service on loopback, standing in for OpenAI's: [builder] makes the app's sign-in code
 * against it, and [browser] approves every authorization at once, as a user who agrees would; a
 * real browser that opens the authorization page gets what [consent] says. The
 * n-th tokens it issues are `test-access-n` and `test-refresh-n`, for an hour. Nothing here is a
 * real account, key or token.
 */
internal class LocalIssuer : AutoCloseable {
    private val server = MockWebServer()

    /** Whether renewals are refused for good, as for a sign-in the user ended in ChatGPT's settings. */
    @Volatile
    var ended: Boolean = false

    /** What the authorization page does in a real browser. */
    @Volatile
    var consent: Consent = Consent.APPROVE

    /** Holds the answer to each revocation until it is open. */
    @Volatile
    var revoking: CountDownLatch = CountDownLatch(0)

    /** The path and form body of each request, in order. */
    val requests: MutableList<String> = CopyOnWriteArrayList()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
            }
        server.start(InetAddress.getByName(LOOPBACK), 0)
    }

    private val origin = "http://$LOOPBACK:${server.port}"
    private val tokens = LocalTokens(origin)

    /** The tokens issued so far, in order. */
    val issued: List<IssuedTokens> get() = tokens.issued

    /** The scopes the next tokens are granted. */
    var scopes: String by tokens::scopes

    /** Builds the app's sign-in code against this issuer. */
    val builder: ChatGptBuilder = builderWaiting(10.minutes)

    /** [builder], with [attempt] as the time one sign-in may take. */
    fun builderWaiting(attempt: Duration): ChatGptBuilder =
        ChatGptBuilder { vault, hostIds, io, scope -> chatGptAt(origin, vault, hostIds, io, scope, attempt) }

    /** Follows the authorization to the app's callback at once, on a thread of its own. */
    val browser: BrowserOpener =
        BrowserOpener { url ->
            approve(url)
            true
        }

    /** The user agrees to the authorization [url]: the browser calls the app back, on a thread of its own. */
    fun approve(url: String): Unit = follow(callbackOf(url.toHttpUrl()))

    /** The user refuses the authorization [url]. */
    fun deny(url: String) {
        follow(refusalOf(url.toHttpUrl()))
    }

    private fun callbackOf(authorize: HttpUrl) =
        authorize.let {
            tokens.nonce = it.queryParameter("nonce")
            val first = it.queryParameter("client_id") != CLIENT
            URI(
                "${it.queryParameter("redirect_uri")}?code=test-code&state=${it.queryParameter("state")}" +
                    if (first) "&client_id=$CLIENT" else "",
            ).toURL()
        }

    /** The authorization page: straight back to the app with the user's answer, or a page that waits for it. */
    private fun page(authorize: HttpUrl): MockResponse =
        when (consent) {
            Consent.APPROVE -> {
                sendTo(callbackOf(authorize))
            }

            Consent.DENY -> {
                sendTo(refusalOf(authorize))
            }

            Consent.WAIT -> {
                MockResponse
                    .Builder()
                    .code(OK)
                    .body("Sign-in page")
                    .build()
            }
        }

    private fun answer(request: RecordedRequest): MockResponse {
        val form = request.body?.utf8().orEmpty()
        requests += "${request.url.encodedPath} $form".trim()
        return when (request.url.encodedPath) {
            SIGN_IN_PAGE -> page(request.url)
            "/.well-known/jwks.json" -> json(tokens.jwks())
            "/.well-known/openid-configuration" -> json(discovery())
            "/api/accounts/oauth/token" -> token(exchange = "grant_type=authorization_code" in form)
            "/oauth/revoke" -> revoked()
            else -> MockResponse.Builder().code(NOT_FOUND).build()
        }
    }

    private fun token(exchange: Boolean): MockResponse =
        if (ended && !exchange) json("""{"error":"invalid_grant"}""", BAD_REQUEST) else json(tokens.grant(exchange))

    private fun revoked(): MockResponse {
        revoking.await(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        return MockResponse.Builder().code(OK).build()
    }

    private fun discovery() = """{"issuer":"$origin","revocation_endpoint":"$origin/oauth/revoke"}"""

    override fun close() = server.close()

    companion object {
        /** The path of the authorization page, with which the [requests] of a browser that opened it start. */
        const val SIGN_IN_PAGE = "/api/accounts/authorize"
    }

    /** What a user does on the authorization page. */
    enum class Consent {
        /** Agrees at once. */
        APPROVE,

        /** Refuses at once. */
        DENY,

        /** Has not answered yet. */
        WAIT,
    }
}

/** What one answer of [LocalIssuer]'s token endpoint gave. */
internal data class IssuedTokens(
    val access: String,
    val refresh: String,
    val id: String,
)

/** The tokens and the signing key of the issuer at [origin]. */
private class LocalTokens(
    private val origin: String,
) {
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()
    private val count = AtomicInteger()

    val issued: MutableList<IssuedTokens> = CopyOnWriteArrayList()

    /** The nonce of the authorization whose code is exchanged next. */
    @Volatile
    var nonce: String? = null

    @Volatile
    var scopes: String = ChatGptEndpoints.SCOPES

    fun jwks(): String {
        val key = keys.public as RSAPublicKey
        return """{"keys":[{"kty":"RSA","kid":"$KID","use":"sig","alg":"RS256","n":"${b64(key.modulus)}",""" +
            """"e":"${b64(key.publicExponent)}"}]}"""
    }

    fun grant(exchange: Boolean): String {
        val n = count.incrementAndGet()
        val access = "test-access-$n"
        val now = System.currentTimeMillis() / MS_PER_S
        val claims =
            """{"iss":"$origin","aud":"$CLIENT","sub":"user-test-1","iat":$now,"exp":${now + HOUR_S},""" +
                """"email":"someone@example.test","email_verified":true,"at_hash":"${idTokenAtHash(access)}"""" +
                (if (exchange) ""","nonce":"$nonce"""" else "") + "}"
        val given = IssuedTokens(access, "test-refresh-$n", signed(claims)).also { issued += it }
        return """{"access_token":"$access","refresh_token":"${given.refresh}","id_token":"${given.id}",""" +
            """"token_type":"Bearer","expires_in":$HOUR_S,"scope":"$scopes"}"""
    }

    private fun signed(claims: String): String {
        val input = b64("""{"alg":"RS256","kid":"$KID","typ":"JWT"}""".toByteArray()) + "." + b64(claims.toByteArray())
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keys.private)
        signer.update(input.toByteArray())
        return input + "." + b64(signer.sign())
    }
}

/** Calls the app back, on a thread of its own. */
private fun follow(callback: URL) {
    thread {
        val connection = callback.openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.responseCode
        connection.disconnect()
    }
}

private fun refusalOf(authorize: HttpUrl) =
    URI(
        "${authorize.queryParameter(
            "redirect_uri",
        )}?error=access_denied&state=${authorize.queryParameter("state")}",
    ).toURL()

private fun sendTo(callback: URL) =
    MockResponse
        .Builder()
        .code(FOUND)
        .addHeader("Location", callback.toString())
        .build()

private fun json(
    body: String,
    code: Int = OK,
) = MockResponse
    .Builder()
    .code(code)
    .addHeader("Content-Type", "application/json")
    .body(body)
    .build()

/** base64url without padding, as JOSE writes it. */
private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

/** The unsigned big-endian bytes of [value], as JWK `n` and `e` hold them. */
private fun b64(value: BigInteger): String = b64(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
