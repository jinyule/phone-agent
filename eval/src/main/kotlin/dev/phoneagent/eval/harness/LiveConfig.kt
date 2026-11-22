package dev.phoneagent.eval.harness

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
 *   `127.0.0.1`, `::1` or `localhost` (no name is resolved), so requests stay on this computer.
 * - `PA_EVAL_MODEL`: [DEFAULT_MODEL] when unset; any other model also needs
 *   `-Peval.allowModel=<the same name>`.
 * - `PA_EVAL_API_KEY`: the key, required, held as a [Secret].
 * - `-Peval.maxRequests`: how many model requests the batch may send, required, at least 1.
 * - `-Peval.protocol`: `chat` (the default) or `responses`, for both modes.
 */
internal class LiveConfig private constructor(
    val baseUrl: HttpUrl,
    val model: String,
    val key: Secret,
    val maxRequests: Int,
    val protocol: ModelProtocol,
) {
    companion object {
        /** The config in [env] and [props] (the `-P` values, without the `-P`). */
        fun of(
            env: Map<String, String>,
            props: Map<String, String>,
        ): LiveConfig {
            val url = env[BASE_URL] ?: DEFAULT_BASE_URL
            // The URL is not quoted: it may hold a user and password.
            val baseUrl = url.toHttpUrlOrNull() ?: fail("$BASE_URL is not an http(s) URL")
            val host = baseUrl.host
            if (host !in LOCAL_HOSTS) fail("$BASE_URL must be on this computer ($LOCAL_HOSTS), not $host")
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
            return LiveConfig(baseUrl, model, Secret(key), maxRequests, protocol)
        }

        private fun fail(problem: String): Nothing = throw LiveConfigException(problem)

        /** The local gateway's OpenAI path. */
        const val DEFAULT_BASE_URL: String = "http://127.0.0.1:3425/v1"

        /** The only model a batch uses unless told otherwise. */
        const val DEFAULT_MODEL: String = "gpt-6-luna"

        private const val BASE_URL = "PA_EVAL_BASE_URL"
        private const val MODEL = "PA_EVAL_MODEL"
        private const val API_KEY = "PA_EVAL_API_KEY"
        private const val ALLOW_MODEL = "eval.allowModel"
        private const val MAX_REQUESTS = "eval.maxRequests"
        private const val PROTOCOL = "eval.protocol"
        private const val CHAT = "chat"
        private const val RESPONSES = "responses"
        private val LOCAL_HOSTS = listOf("127.0.0.1", "::1", "localhost")
    }
}

/** A live batch's config is missing or wrong; nothing was run. */
internal class LiveConfigException(
    message: String,
) : RuntimeException(message)
