package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.BrowserOpener
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.model.openai.ProviderPresets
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

/**
 * A sign-in service on loopback, standing in for OpenAI's: [builder] makes the app's sign-in code
 * against it, and [browser] approves every authorization at once, as a user who agrees would. The
 * n-th tokens it issues are `test-access-n` and `test-refresh-n`, for an hour. Nothing here is a
 * real account, key or token.
 */
internal class LocalIssuer : AutoCloseable {
    private val server = MockWebServer()
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()
    private val issued = AtomicInteger()

    @Volatile
    private var nonce: String? = null

    /** The scopes the next tokens are granted. */
    @Volatile
    var scopes: String = ChatGptEndpoints.SCOPES

    /** Whether renewals are refused for good, as for a sign-in the user ended in ChatGPT's settings. */
    @Volatile
    var ended: Boolean = false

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
        val authorize = url.toHttpUrl()
        val state = authorize.queryParameter("state")
        follow(URI("${authorize.queryParameter("redirect_uri")}?error=access_denied&state=$state").toURL())
    }

    private fun follow(callback: URL) {
        thread {
            val connection = callback.openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.responseCode
            connection.disconnect()
        }
    }

    private fun callbackOf(authorize: HttpUrl) =
        authorize.let {
            nonce = it.queryParameter("nonce")
            val first = it.queryParameter("client_id") != CLIENT
            URI(
                "${it.queryParameter("redirect_uri")}?code=test-code&state=${it.queryParameter("state")}" +
                    if (first) "&client_id=$CLIENT" else "",
            ).toURL()
        }

    private fun answer(request: RecordedRequest): MockResponse {
        val form = request.body?.utf8().orEmpty()
        requests += "${request.url.encodedPath} $form".trim()
        return when (request.url.encodedPath) {
            "/.well-known/jwks.json" -> json(jwks())
            "/.well-known/openid-configuration" -> json(discovery())
            "/api/accounts/oauth/token" -> token(exchange = "grant_type=authorization_code" in form)
            "/oauth/revoke" -> revoked()
            else -> MockResponse.Builder().code(NOT_FOUND).build()
        }
    }

    private fun token(exchange: Boolean): MockResponse =
        if (ended && !exchange) json("""{"error":"invalid_grant"}""", BAD_REQUEST) else json(grant(exchange))

    private fun revoked(): MockResponse {
        revoking.await(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        return MockResponse.Builder().code(OK).build()
    }

    private fun discovery() = """{"issuer":"$origin","revocation_endpoint":"$origin/oauth/revoke"}"""

    private fun jwks(): String {
        val key = keys.public as RSAPublicKey
        return """{"keys":[{"kty":"RSA","kid":"$KID","use":"sig","alg":"RS256","n":"${b64(key.modulus)}",""" +
            """"e":"${b64(key.publicExponent)}"}]}"""
    }

    private fun grant(exchange: Boolean): String {
        val n = issued.incrementAndGet()
        val access = "test-access-$n"
        val now = System.currentTimeMillis() / MS_PER_S
        val claims =
            """{"iss":"$origin","aud":"$CLIENT","sub":"user-test-1","iat":$now,"exp":${now + HOUR_S},""" +
                """"email":"someone@example.test","email_verified":true,"at_hash":"${idTokenAtHash(access)}"""" +
                (if (exchange) ""","nonce":"$nonce"""" else "") + "}"
        return """{"access_token":"$access","refresh_token":"test-refresh-$n","id_token":"${signed(claims)}",""" +
            """"token_type":"Bearer","expires_in":$HOUR_S,"scope":"$scopes"}"""
    }

    private fun signed(claims: String): String {
        val input = b64("""{"alg":"RS256","kid":"$KID","typ":"JWT"}""".toByteArray()) + "." + b64(claims.toByteArray())
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keys.private)
        signer.update(input.toByteArray())
        return input + "." + b64(signer.sign())
    }

    private fun json(
        body: String,
        code: Int = OK,
    ) = MockResponse
        .Builder()
        .code(code)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    override fun close() = server.close()

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val CLIENT = "oaiapp_test-client"
        const val KID = "test-kid"
        const val KEY_BITS = 2048
        const val TIMEOUT_MS = 10_000
        const val MS_PER_S = 1000L
        const val HOUR_S = 3600
        const val OK = 200
        const val BAD_REQUEST = 400
        const val NOT_FOUND = 404
    }
}

/** Where the tests keep their sign-in. */
internal val PLAN_REF = SecretRef("chatgpt/test-1")

/** The main model of [planSettings]. */
internal val PLAN_MODEL = ModelId("test-plan-model")

/** Settings whose main model is a ChatGPT plan's, signed in under [PLAN_REF]. */
internal fun planSettings(): ModelSettings {
    val id = ProviderId("chatgpt")
    val profile = ProviderPresets.CHATGPT.profile(id, Credential.ChatGptPlan(PLAN_REF))
    val models = listOf(StoredModel(PLAN_MODEL, SettingsFixtures.verified))
    return SettingsFixtures.settings(
        providers = listOf(SettingsFixtures.provider(profile, models)),
        roles = mapOf(ModelRole.MAIN to RoleBinding(id, PLAN_MODEL)),
    )
}

/** base64url without padding, as JOSE writes it. */
private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

/** The unsigned big-endian bytes of [value], as JWK `n` and `e` hold them. */
private fun b64(value: BigInteger): String = b64(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
