package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelProtocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A live batch's model config: local gateway, one model unless allowed, a key, a request budget. */
class LiveConfigTest {
    private val env = mapOf("PA_EVAL_API_KEY" to KEY)
    private val props = mapOf("eval.maxRequests" to "70")

    @Test
    fun `the defaults are the local gateway, its one model and chat completions`() {
        val config = LiveConfig.of(env, props)
        assertEquals("http://127.0.0.1:3425/v1", config.baseUrl.toString())
        assertEquals("gpt-6-luna", config.model)
        assertEquals(KEY, config.key.reveal())
        assertEquals(70, config.maxRequests)
        assertEquals(ModelProtocol.OPENAI_CHAT_COMPLETIONS, config.protocol)
        val responses = LiveConfig.of(env, props + ("eval.protocol" to "responses"))
        assertEquals(ModelProtocol.OPENAI_RESPONSES, responses.protocol)
    }

    @Test
    fun `the gateway is on this computer, by one of three names`() {
        for (url in listOf("http://127.0.0.1:1/v1", "http://[::1]:3425/v1", "https://localhost/v1")) {
            LiveConfig.of(env + ("PA_EVAL_BASE_URL" to url), props)
        }
        for (url in listOf(
            "http://10.0.0.2:3425/v1",
            "http://127.0.0.2/v1",
            "http://localhost.example/v1",
            "file:///v1",
        )) {
            assertThrows<LiveConfigException>(url) { LiveConfig.of(env + ("PA_EVAL_BASE_URL" to url), props) }
        }
    }

    @Test
    fun `the gateway's host must be written as one of the three names, not only parse to one`() {
        for (url in listOf("http://u:$KEY@127.0.0.1:3425/v1", "http://127.0.0.1\\@other/v1")) {
            assertEquals("127.0.0.1", LiveConfig.of(env + ("PA_EVAL_BASE_URL" to url), props).baseUrl.host)
        }
        val written = "PA_EVAL_BASE_URL must write its host as one of [127.0.0.1, ::1, localhost]"
        val lookalikes =
            listOf(
                "http://LOCALHOST/v1",
                "http://local%68ost/v1",
                "http://[0:0:0:0:0:0:0:1]/v1",
                "http://u:$KEY@LocalHost:3425/v1",
            )
        val answers =
            lookalikes.map { url ->
                runCatching { LiveConfig.of(env + ("PA_EVAL_BASE_URL" to url), props) }.exceptionOrNull()?.message
            }
        assertEquals(lookalikes.map { written }, answers, "each is refused for how it writes its host")
    }

    @Test
    fun `another model needs to be allowed by name`() {
        val other = env + ("PA_EVAL_MODEL" to "gpt-other")
        assertThrows<LiveConfigException> { LiveConfig.of(other, props) }
        assertThrows<LiveConfigException> { LiveConfig.of(other, props + ("eval.allowModel" to "gpt-6-luna")) }
        assertEquals("gpt-other", LiveConfig.of(other, props + ("eval.allowModel" to "gpt-other")).model)
    }

    @Test
    fun `the key and the budget are required, and the key is in no message`() {
        val failures =
            listOf(
                { LiveConfig.of(emptyMap(), props) },
                { LiveConfig.of(env + ("PA_EVAL_API_KEY" to " "), props) },
                { LiveConfig.of(env, emptyMap()) },
                { LiveConfig.of(env, mapOf("eval.maxRequests" to "0")) },
                { LiveConfig.of(env, mapOf("eval.maxRequests" to "many")) },
                { LiveConfig.of(env, props + ("eval.protocol" to "anthropic")) },
                { LiveConfig.of(env + ("PA_EVAL_BASE_URL" to "not a url $KEY"), props) },
            ).map { assertThrows<LiveConfigException> { it() } }
        assertEquals(7, failures.size)
        assertFalse(failures.any { KEY in it.message.orEmpty() }, failures.map { it.message }.toString())
    }

    @Test
    fun `mode A's capabilities are the app form's defaults unless given, and checked`() {
        val defaults = LiveConfig.of(env, props).capabilities
        assertEquals(ModelCapabilities(tools = true, vision = false, contextTokens = 128_000), defaults)
        val window = "$MIN_CONTEXT_TOKENS"
        val given = props + mapOf("eval.tools" to "false", "eval.vision" to "true", "eval.contextTokens" to window)
        assertEquals(
            ModelCapabilities(tools = false, vision = true, contextTokens = MIN_CONTEXT_TOKENS),
            LiveConfig.of(env, given).capabilities,
        )
        val atLeast = "is not a count of at least $MIN_CONTEXT_TOKENS tokens"
        val cases =
            listOf(
                "eval.tools" to "yes" to "-Peval.tools 'yes' is not true or false",
                "eval.vision" to "1" to "-Peval.vision '1' is not true or false",
                "eval.contextTokens" to "${MIN_CONTEXT_TOKENS - 1}" to
                    "-Peval.contextTokens '${MIN_CONTEXT_TOKENS - 1}' $atLeast",
                "eval.contextTokens" to "128k" to "-Peval.contextTokens '128k' $atLeast",
            )
        for ((value, problem) in cases) {
            val failure = assertThrows<LiveConfigException>(problem) { LiveConfig.of(env, props + value) }
            assertEquals(problem, failure.message)
        }
    }

    private companion object {
        const val KEY = "test-key-not-real"
    }
}
