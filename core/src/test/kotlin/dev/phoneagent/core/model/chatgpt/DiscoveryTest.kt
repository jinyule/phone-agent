package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** [Discovery]: which revocation endpoints are taken from the document, and when it is fetched. */
@Suppress("InjectDispatcher") // Real sockets: blocking OkHttp calls need the I/O dispatcher production uses.
class DiscoveryTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val issuer = "http://127.0.0.1:${server.port}"
    private val time = TestTimeSource()
    private val discovery = Discovery(AuthHttp(Dispatchers.IO), ChatGptEndpoints(issuer), time)

    @AfterEach
    fun closeServer() = server.close()

    private fun document(
        revocation: String? = "$issuer/oauth/revoke",
        documentIssuer: String? = issuer,
    ): String {
        val members =
            listOfNotNull(
                documentIssuer?.let { "\"issuer\":\"$it\"" },
                revocation?.let { "\"revocation_endpoint\":\"$it\"" },
                "\"jwks_uri\":\"$issuer/.well-known/jwks.json\"",
            )
        return members.joinToString(",", "{", "}")
    }

    private fun serve(body: String) = server.enqueue(MockResponse.Builder().body(body).build())

    private fun endpoint() = runBlocking { withTimeout(30.seconds) { discovery.revocationEndpoint() } }

    @Test
    fun `the endpoint is read from discovery and kept for a day`() {
        serve(document())
        assertEquals("$issuer/oauth/revoke", endpoint()?.toString())
        assertEquals("/.well-known/openid-configuration", server.takeRequest(5, TimeUnit.SECONDS)?.url?.encodedPath)
        time += 23.hours
        assertEquals("$issuer/oauth/revoke", endpoint()?.toString())
        assertEquals(1, server.requestCount, "kept")
        time += 1.hours
        serve(document("$issuer/oauth/revoke2"))
        assertEquals("$issuer/oauth/revoke2", endpoint()?.toString())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `an endpoint off the issuer's origin, or a document of another issuer, is refused`() {
        val host = "localhost:${server.port}"
        val documents =
            mapOf(
                "other issuer" to document(documentIssuer = "http://127.0.0.2:${server.port}"),
                "issuer with a slash" to document(documentIssuer = "$issuer/"),
                "no issuer" to document(documentIssuer = null),
                "no endpoint" to document(revocation = null),
                "not a URL" to document(revocation = "revoke"),
                "other scheme" to document(revocation = "https://127.0.0.1:${server.port}/oauth/revoke"),
                "other host" to document(revocation = "http://$host/oauth/revoke"),
                "other port" to document(revocation = "http://127.0.0.1:${server.port + 1}/oauth/revoke"),
                "user" to document(revocation = "http://user@127.0.0.1:${server.port}/oauth/revoke"),
                "password" to document(revocation = "http://:secret@127.0.0.1:${server.port}/oauth/revoke"),
                "query" to document(revocation = "$issuer/oauth/revoke?x=1"),
                "empty query" to document(revocation = "$issuer/oauth/revoke?"),
                "fragment" to document(revocation = "$issuer/oauth/revoke#x"),
                "endpoint a number" to document().replace("\"$issuer/oauth/revoke\"", "1"),
                "member twice" to document().replace("{", "{\"issuer\":\"$issuer\","),
                "not JSON" to "revocation_endpoint=$issuer/oauth/revoke",
            )
        val taken =
            documents.filter { (_, body) ->
                serve(body)
                endpoint() != null
            }
        assertEquals(emptyList<String>(), taken.keys.toList())
        assertEquals(documents.size, server.requestCount, "nothing refused is kept: every call fetched")
    }

    @Test
    fun `a failed fetch gives no endpoint`() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(500)
                .body(document())
                .build(),
        )
        assertNull(endpoint())
        serve(document())
        assertEquals("$issuer/oauth/revoke", endpoint()?.toString(), "fetched again at once")
    }
}
