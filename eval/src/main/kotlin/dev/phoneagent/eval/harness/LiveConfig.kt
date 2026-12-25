package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.eval.mcp.Secret
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * What a live batch sends model requests with, read from the environment and the `-P` values
 * before any device is touched or request sent; a wrong value fails here ([LiveConfigException]),
 * and the message never holds the key.
 *
 * - `PA_EVAL_BASE_URL`: the gateway, [DEFAULT_BASE_URL] when unset; its host must be written as
 *   `127.0.0.1`, `[::1]` or `localhost`, just so (no name is resolved), so requests stay on this
 *   computer: the host as written is checked, and the host the URL is parsed to, which is where
 *   the requests go.
 * - `PA_EVAL_MODEL`: [DEFAULT_MODEL] when unset; any other model also needs
 *   `-Peval.allowModel=<the same name>`.
 * - `PA_EVAL_API_KEY`: the key, required, held as a [Secret].
 * - `-Peval.maxRequests`: how many model requests the batch may send, required, at least 1.
 * - `-Peval.protocol`: `chat` (the default) or `responses`, for both modes.
 * - `-Peval.tools`, `-Peval.vision` (`true` or `false`) and `-Peval.contextTokens` (at least
 *   [MIN_CONTEXT_TOKENS]): the model's [capabilities], by default tools, no images and 128,000
 *   tokens. Mode A's model has them; mode B's phone is told the window and the images
 *   ([PhoneModelConfig]), and finds out about tools itself. Nothing is asked of the gateway: a
 *   phone whose gateway lists the model as taking images sends them all the same.
 */
internal class LiveConfig private constructor(
    val baseUrl: HttpUrl,
    val model: String,
    val key: Secret,
    val maxRequests: Int,
    val protocol: ModelProtocol,
    val capabilities: ModelCapabilities,
) {
    companion object {
        /** The config in [env] and [props] (the `-P` values, without the `-P`). */
        fun of(
            env: Map<String, String>,
            props: Map<String, String>,
        ): LiveConfig {
            val baseUrl = local(env[BASE_URL] ?: DEFAULT_BASE_URL)
            val model = env[MODEL] ?: DEFAULT_MODEL
            if (model != DEFAULT_MODEL && props[ALLOW_MODEL] != model) {
                fail("$MODEL '$model' is not $DEFAULT_MODEL; run with -P$ALLOW_MODEL=$model to use it")
            }
            val key = env[API_KEY]?.takeIf { it.isNotBlank() } ?: fail("$API_KEY is not set")
            val most = props[MAX_REQUESTS] ?: fail("-P$MAX_REQUESTS is required: the most requests the batch sends")
            val maxRequests =
                most.toIntOrNull()?.takeIf { it > 0 } ?: fail("-P$MAX_REQUESTS '$most' is not a count of at least 1")
            val protocol =
                when (val name = props[PROTOCOL] ?: CHAT) {
                    CHAT -> ModelProtocol.OPENAI_CHAT_COMPLETIONS
                    RESPONSES -> ModelProtocol.OPENAI_RESPONSES
                    else -> fail("-P$PROTOCOL '$name' is neither $CHAT nor $RESPONSES")
                }
            val capabilities =
                ModelCapabilities(
                    tools = flag(props, TOOLS, default = true),
                    vision = flag(props, VISION, default = false),
                    contextTokens = window(props[CONTEXT_TOKENS]),
                )
            return LiveConfig(baseUrl, model, Secret(key), maxRequests, protocol, capabilities)
        }

        /** [url] once it is on this computer, as written and as parsed. */
        private fun local(url: String): HttpUrl {
            // The URL is not quoted: it may hold a user and password.
            val baseUrl = url.toHttpUrlOrNull() ?: fail("$BASE_URL is not an http(s) URL")
            val host = baseUrl.host
            if (host !in LOCAL_HOSTS) fail("$BASE_URL must be on this computer ($LOCAL_HOSTS), not $host")
            if (writtenHost(url) !in LOCAL_HOSTS) fail("$BASE_URL must write its host as one of $LOCAL_HOSTS")
            return baseUrl
        }

        private fun flag(
            props: Map<String, String>,
            name: String,
            default: Boolean,
        ): Boolean {
            val value = props[name] ?: return default
            return value.toBooleanStrictOrNull() ?: fail("-P$name '$value' is not true or false")
        }

        private fun window(value: String?): Int {
            value ?: return DEFAULT_CONTEXT_TOKENS
            return value.toIntOrNull()?.takeIf { it >= MIN_CONTEXT_TOKENS }
                ?: fail("-P$CONTEXT_TOKENS '$value' is not a count of at least $MIN_CONTEXT_TOKENS tokens")
        }

        private fun fail(problem: String): Nothing = throw LiveConfigException(problem)

        /** The local gateway's OpenAI path. */
        const val DEFAULT_BASE_URL: String = "http://127.0.0.1:3425/v1"

        /** The only model a batch uses unless told otherwise. */
        const val DEFAULT_MODEL: String = "gpt-6-luna"

        /** The names of the `-P` values a config is read from. */
        val NAMES: Set<String> = setOf(ALLOW_MODEL, MAX_REQUESTS, PROTOCOL, TOOLS, VISION, CONTEXT_TOKENS)

        private const val BASE_URL = "PA_EVAL_BASE_URL"
        private const val MODEL = "PA_EVAL_MODEL"
        private const val API_KEY = "PA_EVAL_API_KEY"
        private const val ALLOW_MODEL = "eval.allowModel"
        private const val MAX_REQUESTS = "eval.maxRequests"
        private const val PROTOCOL = "eval.protocol"
        private const val CHAT = "chat"
        private const val RESPONSES = "responses"
        private const val TOOLS = "eval.tools"
        private const val VISION = "eval.vision"
        private const val CONTEXT_TOKENS = "eval.contextTokens"
        private const val DEFAULT_CONTEXT_TOKENS = 128_000
        private val LOCAL_HOSTS = listOf("127.0.0.1", "::1", "localhost")
    }
}

/** A live batch's config is missing or wrong; nothing was run. */
internal class LiveConfigException(
    message: String,
) : RuntimeException(message)

/**
 * The host of [url] as written: what its authority (from after `//` up to the first `/`, `\`, `?`
 * or `#`) holds after the last `@` and before the port, an IPv6 literal without its brackets.
 */
private fun writtenHost(url: String): String {
    val hostPort = url.substringAfter("//", "").takeWhile { it !in AUTHORITY_END }.substringAfterLast('@')
    return if (hostPort.startsWith('[')) hostPort.substringBefore(']').drop(1) else hostPort.substringBefore(':')
}

private const val AUTHORITY_END = "/\\?#"
