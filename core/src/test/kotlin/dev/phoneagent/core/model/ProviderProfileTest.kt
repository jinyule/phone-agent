package dev.phoneagent.core.model

import dev.phoneagent.core.ids.ProviderId
import kotlinx.serialization.json.Json
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ProviderProfileTest {
    private val key = Credential.ApiKey(SecretRef("provider/deepseek"))

    private val base =
        ProviderProfile(
            ProviderId("deepseek"),
            "DeepSeek",
            ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            "https://api.deepseek.com/v1",
            key,
            preset = "deepseek",
        )

    @Test
    fun `valid profiles round-trip with every credential kind`() {
        val profiles =
            listOf(
                base.copy(
                    reasoningField = "reasoning_content",
                    echoReasoning = true,
                    headers =
                        mapOf("X-Title" to "PhoneAgent"),
                ),
                base.copy(
                    protocol = ModelProtocol.OPENAI_RESPONSES,
                    baseUrl = "https://api.openai.com/v1",
                    credential = Credential.ChatGptPlan(SecretRef("chatgpt")),
                ),
                base.copy(
                    protocol = ModelProtocol.ANTHROPIC_MESSAGES,
                    baseUrl = "http://127.0.0.1:11434",
                    credential = Credential.None,
                ),
            )
        profiles.forEach { assertEquals(it, Json.decodeFromString<ProviderProfile>(Json.encodeToString(it))) }
        assertEquals("""{"type":"api_key","secretRef":"provider/deepseek"}""", Json.encodeToString<Credential>(key))
        assertEquals("chatgpt", SecretRef("chatgpt").toString())
    }

    @Test
    fun `configuration errors fail loudly`() {
        val bad =
            listOf<() -> Any>(
                { base.copy(displayName = " ") },
                { base.copy(baseUrl = "ftp://x") },
                { base.copy(baseUrl = "https://x/v1/") },
                { base.copy(baseUrl = "https://x?y") },
                { base.copy(headers = mapOf("Authorization" to "Bearer sk-test-not-a-real-key")) },
                { base.copy(headers = mapOf("x-api-key" to "sk-test-not-a-real-key")) },
                { base.copy(headers = mapOf("bad header" to "x")) },
                { base.copy(credential = Credential.ChatGptPlan(SecretRef("s"))) },
                { base.copy(protocol = ModelProtocol.ANTHROPIC_MESSAGES, reasoningField = "r") },
                // EXTERNAL names the MCP client of a task, never a provider (D7).
                { base.copy(protocol = ModelProtocol.EXTERNAL) },
                { base.copy(echoReasoning = true) },
                { SecretRef(" ") },
            )
        bad.forEachIndexed { index, make -> assertThrows<IllegalArgumentException>("case $index") { make() } }
    }

    @Test
    fun `secrets cannot hide in the url or in headers`() {
        val secret = "sk-test-not-a-real-key"
        listOf(
            "https://user:$secret@api.example.test/v1",
            "https://$secret@api.example.test",
            // Not a valid authority: java.net.URI would quote it in its own error message.
            "https://user:$secret^x@api.example.test/v1",
        ).forEach { url ->
            val inUrl = assertThrows<IllegalArgumentException>(url) { base.copy(baseUrl = url) }
            assertFalse(secret in inUrl.message.orEmpty(), "the error must not echo the url: ${inUrl.message}")
        }
        val accepted =
            listOf(
                "X-Goog-Api-Key",
                "x-portkey-api-key",
                "X-Auth-Token",
                "X-Client-Secret",
                "Set-Cookie",
                "X-Access-Token",
            ).mapNotNull { name ->
                val error = runCatching { base.copy(headers = mapOf(name to secret)) }.exceptionOrNull()
                when {
                    error !is IllegalArgumentException -> "$name accepted"
                    secret in error.message.orEmpty() -> "$name: value echoed in '${error.message}'"
                    else -> null
                }
            }
        assertEquals(emptyList<String>(), accepted, "credential-like header names")
    }

    @Test
    fun `headers are copied when a profile is made, for every protocol`() {
        val leaked =
            ModelProtocol.entries.filter { it != ModelProtocol.EXTERNAL }.filter { protocol ->
                val live = mutableMapOf("X-Title" to "PhoneAgent")
                val copied = base.copy(protocol = protocol, headers = live)
                val made = ProviderProfile(base.id, base.displayName, protocol, base.baseUrl, key, live)
                live["X-Title"] = "Other"
                live["Authorization"] = "Bearer added-later"
                listOf(copied.headers, made.headers) != List(2) { mapOf("X-Title" to "PhoneAgent") }
            }
        assertEquals(emptyList<ModelProtocol>(), leaked)
    }

    @Test
    fun `a profile's headers cannot be changed through the map it hands out`() {
        val headers = mapOf("X-Title" to "PhoneAgent", "X-Org" to "team")
        val profile = base.copy(headers = headers)
        val handedOut = profile.headers as MutableMap<String, String>
        assertThrows<UnsupportedOperationException> { handedOut["Authorization"] = "Bearer added-later" }
        assertEquals(headers, profile.headers)
    }

    @Test
    fun `the headers checked are the headers kept`() {
        val shifting = FirstReadDiffers(first = mapOf("Authorization" to "Bearer x"), later = mapOf("X-Title" to "a"))
        assertThrows<IllegalArgumentException> { base.copy(headers = shifting) }
    }

    @Test
    fun `a plan profile's rule against extra headers reads the headers kept`() {
        val plan =
            base.copy(
                protocol = ModelProtocol.OPENAI_RESPONSES,
                baseUrl = "https://api.openai.com/v1",
                credential = Credential.ChatGptPlan(SecretRef("chatgpt")),
            )
        val shifting = FirstReadDiffers(first = mapOf("X-Title" to "a"), later = emptyMap())
        assertThrows<IllegalArgumentException> { plan.copy(headers = shifting) }
    }

    @Test
    fun `profiles differing in one field are not equal, and copy keeps the rest`() {
        val full = base.copy(headers = mapOf("X-Title" to "PhoneAgent"), reasoningField = "r", echoReasoning = true)
        val pairs =
            mapOf(
                "id" to (full to full.copy(id = ProviderId("other"))),
                "displayName" to (full to full.copy(displayName = "Other")),
                "protocol" to (base to base.copy(protocol = ModelProtocol.OPENAI_RESPONSES)),
                "baseUrl" to (full to full.copy(baseUrl = "https://api.example.test/v1")),
                "credential" to (full to full.copy(credential = Credential.None)),
                "headers" to (full to full.copy(headers = mapOf("X-Title" to "Other"))),
                "reasoningField" to (full to full.copy(reasoningField = "other")),
                "echoReasoning" to (full to full.copy(echoReasoning = false)),
                "preset" to (full to full.copy(preset = null)),
            )
        assertEquals(emptyList<String>(), pairs.filterValues { (a, b) -> a == b }.keys.toList(), "equal")
        val rebuilt = Json.decodeFromString<ProviderProfile>(Json.encodeToString(full))
        assertEquals(listOf(full, full), listOf(full.copy(), rebuilt))
        assertEquals(listOf(full.hashCode(), full.hashCode()), listOf(full.copy().hashCode(), rebuilt.hashCode()))
        assertFalse(full.equals(full.toString()))
    }

    @Test
    fun `the JSON form names every field and leaves defaults out`() {
        val full = base.copy(headers = mapOf("X-Title" to "PhoneAgent"), reasoningField = "r", echoReasoning = true)
        assertEquals(
            """{"id":"deepseek","displayName":"DeepSeek","protocol":"OPENAI_CHAT_COMPLETIONS",""" +
                """"baseUrl":"https://api.deepseek.com/v1","credential":{"type":"api_key",""" +
                """"secretRef":"provider/deepseek"},"headers":{"X-Title":"PhoneAgent"},"reasoningField":"r",""" +
                """"echoReasoning":true,"preset":"deepseek"}""",
            Json.encodeToString(full),
        )
        assertEquals(
            """{"id":"deepseek","displayName":"DeepSeek","protocol":"OPENAI_CHAT_COMPLETIONS",""" +
                """"baseUrl":"https://api.deepseek.com/v1","credential":{"type":"api_key",""" +
                """"secretRef":"provider/deepseek"},"preset":"deepseek"}""",
            Json.encodeToString(base),
        )
    }

    @Test
    fun `toString masks header values`() {
        val profile = base.copy(headers = mapOf("X-Title" to "PhoneAgent", "OpenAI-Organization" to "org-private"))
        val text = profile.toString()
        assertFalse("org-private" in text || "PhoneAgent" in text, text)
        assertTrue("X-Title" in text && "OpenAI-Organization" in text && "deepseek" in text, text)
    }

    @Test
    fun `addresses the HTTP client refuses are refused here, without echoing them`() {
        val outcomes =
            listOf(
                "http://127.0.0.1:0/v1",
                "http://127.0.0.1:65536/v1",
                "http://192.168.1.5:99999/v1",
                "https://api.example.test:99999",
            ).associateWith { url -> runCatching { base.copy(baseUrl = url) }.exceptionOrNull() }
        assertEquals(emptyList<String>(), outcomes.filterValues { it !is IllegalArgumentException }.keys.toList())
        outcomes.forEach { (url, error) ->
            assertFalse(url.substringAfter("://") in error?.message.orEmpty(), "echoed: ${error?.message}")
        }
        listOf("http://127.0.0.1:1/v1", "http://127.0.0.1:65535/v1", "https://api.example.test:8443/v1")
            .forEach { url -> assertEquals(url, base.copy(baseUrl = url).baseUrl) }
    }

    @Test
    fun `every accepted address is one the HTTP client accepts`() {
        val accepted =
            listOf(
                "https://api.example.test",
                "https://api.example.test:443/v1/beta",
                "http://[::1]:11434/v1",
                "http://[fd12:3456::1]",
                "http://desktop.local",
                "http://my_box.local:11434",
                "https://xn--bcher-kva.example/v1",
                "https://b\u00fccher.example/v1",
                "http://127.0.0.1:65535",
                "http://127.0.0.1:0",
                "http://127.0.0.1:65536",
                "https://api.example.test:-1",
                "https://api.example.test:",
            ).filter { url -> runCatching { base.copy(baseUrl = url) }.isSuccess }
        assertEquals(
            emptyList<String>(),
            accepted.filter { "$it/models".toHttpUrlOrNull() == null },
            "accepted here but refused by OkHttp",
        )
    }

    @Test
    fun `header values the HTTP client refuses are refused here, naming the header only`() {
        val nul = Char(0).toString()
        val outcomes =
            listOf("caf\u00e9", "line\nbreak", "a${nul}b", "del${Char(127)}").associateWith { value ->
                runCatching { base.copy(headers = mapOf("X-Note" to value)) }.exceptionOrNull()
            }
        assertEquals(
            emptyList<String>(),
            outcomes.filterValues { it !is IllegalArgumentException }.keys.map { it.toByteArray().toList() },
            "values accepted (as bytes)",
        )
        outcomes.forEach { (value, error) ->
            assertTrue("X-Note" in error?.message.orEmpty(), "${error?.message}")
            assertFalse(value in error?.message.orEmpty(), "echoed: ${error?.message}")
        }
        val fine = mapOf("X-Note" to "tab\there ~!", "X-Title" to "PhoneAgent")
        assertEquals(fine, base.copy(headers = fine).headers)
        fine.toHeaders()
    }

    @Test
    fun `plain http is only for local servers`() {
        listOf(
            "http://127.0.0.1:11434",
            "http://localhost:11434/v1",
            "http://10.0.2.2:8080",
            "http://192.168.1.20:11434/v1",
            "http://172.16.0.5",
            "http://169.254.1.1",
            "http://[::1]:11434",
            "http://[fd12:3456::1]:8080",
            "http://desktop.local:11434",
        ).forEach { url -> assertEquals(url, base.copy(baseUrl = url).baseUrl) }
        listOf(
            "http://api.openai.com/v1",
            "http://8.8.8.8",
            "http://172.32.0.1",
            "http://[2001:db8::1]",
            "http://localhost.example.com",
        ).filter { url -> runCatching { base.copy(baseUrl = url) }.isSuccess }
            .let { assertEquals(emptyList<String>(), it, "remote plain-http urls that were accepted") }
    }
}

/** A map whose first iteration shows [first] and every later one [later]. */
private class FirstReadDiffers(
    private val first: Map<String, String>,
    private val later: Map<String, String>,
) : AbstractMap<String, String>() {
    private var iterated = false

    override val entries: Set<Map.Entry<String, String>> =
        object : AbstractSet<Map.Entry<String, String>>() {
            override val size: Int get() = if (iterated) later.size else first.size

            override fun iterator(): Iterator<Map.Entry<String, String>> =
                if (iterated) {
                    later.entries.iterator()
                } else {
                    iterated = true
                    first.entries.iterator()
                }
        }
}
