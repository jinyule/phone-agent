package dev.phoneagent.core.model.chatgpt

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** [ChatGptEndpoints], [ClientId] and [AuthorizeRequest]: fixed values, and what each kind of attempt sends. */
class AuthorizeRequestTest {
    private val secrets = AttemptSecrets.fresh(ScriptedRandom(listOf(bytes(1), bytes(2), bytes(3))))
    private val host = HostId.parse("urn:uuid:3f2504e0-4f89-41d3-9a0c-0305e82c3301")!!
    private val redirect = "http://127.0.0.1:1455/auth/callback"
    private val issued = ClientId.parse("oaiapp_test-client.1")!!

    private fun request(authorization: Authorization) =
        AuthorizeRequest(ChatGptEndpoints.OPENAI, authorization, host, redirect, secrets)

    private fun query(authorization: Authorization): List<Pair<String, String?>> {
        val url = request(authorization).url.toHttpUrl()
        return (0 until url.querySize).map { url.queryParameterName(it) to url.queryParameterValue(it) }
    }

    @Test
    fun `the production endpoints are the documented ones`() {
        val openai = ChatGptEndpoints.OPENAI
        assertEquals("https://auth.openai.com", openai.issuer)
        assertEquals("https://auth.openai.com/api/accounts/authorize", openai.authorize.toString())
        assertEquals("https://auth.openai.com/api/accounts/oauth/token", openai.token.toString())
        assertEquals("https://auth.openai.com/.well-known/jwks.json", openai.jwks.toString())
        assertEquals("https://auth.openai.com/.well-known/openid-configuration", openai.discovery.toString())
        assertEquals("https://api.openai.com/v1", ChatGptEndpoints.RESOURCE)
        assertEquals(
            "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct",
            ChatGptEndpoints.SCOPES,
        )
        assertEquals("chatgpt.tokens.use.direct", ChatGptEndpoints.PLAN_SCOPE)
        assertEquals("PhoneAgent", ChatGptEndpoints.AGENT_NAME)
        assertEquals("https://chatgpt.com/settings/usage", ChatGptEndpoints.USAGE_PAGE)
    }

    @Test
    fun `a test issuer moves every endpoint to its origin`() {
        val local = ChatGptEndpoints("http://127.0.0.1:4711")
        assertEquals("http://127.0.0.1:4711/api/accounts/oauth/token", local.token.toString())
        assertEquals("http://127.0.0.1:4711/", local.origin.toString())
    }

    @Test
    fun `an issuer must be an origin written as one`() {
        for (issuer in listOf(
            "https://auth.openai.com/",
            "https://auth.openai.com/x",
            "https://auth.openai.com?a=b",
            "https://user@auth.openai.com",
            "https://AUTH.openai.com",
            "https://auth.openai.com:443",
        )) {
            assertThrows<IllegalArgumentException>(issuer) { ChatGptEndpoints(issuer) }
        }
    }

    @Test
    fun `a new registration sends the dynamic client, the app name and the host, and no hints`() {
        assertEquals(
            listOf(
                "response_type" to "code",
                "client_id" to "dynamic_agent_client",
                "redirect_uri" to redirect,
                "scope" to ChatGptEndpoints.SCOPES,
                "resource" to "https://api.openai.com/v1",
                "state" to secrets.state,
                "nonce" to secrets.nonce,
                "code_challenge" to secrets.challenge,
                "code_challenge_method" to "S256",
                "ext_agent_host_id" to host.value,
                "agent_name_hint" to "PhoneAgent",
            ),
            query(Authorization.NewRegistration),
        )
    }

    @Test
    fun `a returning sign-in sends the issued client, the host and the hints it has, and no app name`() {
        val returning =
            Authorization.Returning(
                issued,
                idTokenHint = "id.token.hint",
                loginHint = "a@example.com",
                consent = false,
            )
        val sent = query(returning).toMap()
        assertEquals(issued.value, sent["client_id"])
        assertEquals(host.value, sent["ext_agent_host_id"])
        assertEquals("id.token.hint", sent["id_token_hint"])
        assertEquals("a@example.com", sent["login_hint"])
        assertFalse("agent_name_hint" in sent)
        assertFalse("prompt" in sent)
        assertFalse("force_reconsent" in sent)
        assertEquals(redirect, sent["redirect_uri"])
        assertEquals(ChatGptEndpoints.SCOPES, sent["scope"])

        val bare = query(Authorization.Returning(issued, idTokenHint = null, loginHint = null, consent = false)).toMap()
        assertFalse("id_token_hint" in bare)
        assertFalse("login_hint" in bare)
        assertEquals(10, bare.size)
    }

    @Test
    fun `turning plan use on asks for consent again, never force_reconsent`() {
        val sent = query(Authorization.Returning(issued, idTokenHint = null, loginHint = null, consent = true))
        assertEquals("prompt" to "consent", sent.last())
        assertFalse(sent.any { it.first == "force_reconsent" })
        assertEquals(ChatGptEndpoints.SCOPES, sent.toMap()["scope"], "the complete scope set")
    }

    @Test
    fun `every value is percent-encoded but for the unreserved characters`() {
        val url =
            request(
                Authorization.Returning(issued, idTokenHint = null, loginHint = "a+b@exa mple.com/é", consent = false),
            ).url
        assertTrue(url.startsWith("https://auth.openai.com/api/accounts/authorize?response_type=code&"), url)
        assertTrue("&redirect_uri=http%3A%2F%2F127.0.0.1%3A1455%2Fauth%2Fcallback&" in url, url)
        assertTrue(
            "&scope=openid%20profile%20email%20offline_access%20resource.invoke%20chatgpt.tokens.use.direct&" in url,
        )
        assertTrue("&login_hint=a%2Bb%40exa%20mple.com%2F%C3%A9" in url, url)
        assertTrue("&client_id=oaiapp_test-client.1&" in url)
        assertEquals(
            "-._~AZaz09%21%2A%27%28%29%3B%3A%40%26%3D%2B%24%2C%2F%3F%23%5B%5D",
            percentEncoded("-._~AZaz09!*'();:@&=+$,/?#[]"),
        )
    }

    @Test
    fun `toString shows the kind of attempt and nothing of the URL`() {
        val returning =
            Authorization.Returning(
                issued,
                idTokenHint = "id.token.hint",
                loginHint = "a@example.com",
                consent = true,
            )
        for (text in listOf(request(returning).toString(), returning.toString())) {
            for (value in listOf(
                secrets.state,
                secrets.nonce,
                secrets.challenge,
                "id.token.hint",
                "a@example.com",
                redirect,
            )) {
                assertFalse(value in text, "$value in $text")
            }
        }
        assertEquals(
            "AuthorizeRequest(Returning(clientId=oaiapp_test-client.1, consent=true))",
            request(returning).toString(),
        )
        assertEquals("AuthorizeRequest(NewRegistration)", request(Authorization.NewRegistration).toString())
    }

    @Test
    fun `a client id is an issued one in the URL-safe set`() {
        assertEquals("oaiapp_EHBV7pzdMtehZ7j6Ypgyje-F", ClientId.parse("oaiapp_EHBV7pzdMtehZ7j6Ypgyje-F")?.value)
        assertEquals("a.b~c", ClientId.parse("a.b~c").toString())
        for (bad in listOf(
            "",
            "dynamic_agent_client",
            "a b",
            "a/b",
            "a%20b",
            "a\nb",
            "é",
            "a".repeat(ClientId.MAX_LENGTH + 1),
        )) {
            assertNull(ClientId.parse(bad), bad)
        }
        assertEquals(ClientId.MAX_LENGTH, ClientId.parse("a".repeat(ClientId.MAX_LENGTH))?.value?.length)
        val boxed: Any = issued
        assertEquals(issued.value, boxed.javaClass.getMethod("getValue").invoke(boxed), "the getter Java callers use")
    }

    private fun bytes(fill: Int) = ByteArray(RANDOM_BYTES) { fill.toByte() }
}
