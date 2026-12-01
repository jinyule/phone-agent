package dev.phoneagent.core.protocol.http

/**
 * The checks of a request head before its body is read (design §5.3–5.5, D15–D17), in this order:
 * `Host`, `Origin`, the token, path and method, `Content-Type`, then the body's framing. A request
 * that fails one is refused by it, so a request without the token learns nothing about the rest,
 * and no body is read before the token is verified.
 *
 * - `Host`: exactly one, `127.0.0.1:<port>` or `localhost:<port>`, host case-insensitive (else 403;
 *   none or several are 400).
 * - `Origin`: none, or one that is `http://` and such a host (else 403): no page of another origin,
 *   another port included, gets in (DNS rebinding).
 * - Token: 429 with `Retry-After` while [AuthLimiter.blocked]; then exactly one
 *   `Authorization: Bearer <token>` with a well-formed token the [TokenVerifier] accepts, else 401
 *   with `WWW-Authenticate: Bearer`. Only a request that sent `Authorization` counts as a failure:
 *   one without (a page's `<img>` or prefetch, which sends no `Origin`) cannot lock the computer
 *   out. A malformed token never reaches the verifier.
 * - Path `/mcp` (else 404), method `POST` (else 405 with `Allow: POST`).
 * - `Content-Type` `application/json`, parameters allowed (else 415).
 * - Framing: `Content-Length` only (D15). With `Transfer-Encoding` 400 when a length is given too,
 *   else 411; no length 411; several `Content-Length` lines or a value that is not digits 400; a
 *   length past [ToolServerConfig.maxBodyBytes] 413.
 */
internal class Gate(
    private val config: ToolServerConfig,
    private val tokens: TokenVerifier,
    private val limiter: AuthLimiter,
) {
    private val hosts = setOf("127.0.0.1:${config.port}", "localhost:${config.port}")
    private val origins = hosts.map { "http://$it" }.toSet()

    /** Whether [head] may go on, and with how long a body. */
    fun admit(head: HttpHead): Admission =
        when {
            head.values(HOST).size != 1 -> {
                Refusal(BAD_REQUEST)
            }

            head.values(HOST).single().lowercase() !in hosts -> {
                Refusal(FORBIDDEN)
            }

            head.values(ORIGIN).any { it.lowercase() !in origins } || head.values(ORIGIN).size > 1 -> {
                Refusal(FORBIDDEN)
            }

            else -> {
                authorized(head)
            }
        }

    private fun authorized(head: HttpHead): Admission =
        when {
            limiter.blocked() -> {
                Refusal(TOO_MANY_REQUESTS, "Retry-After" to "${ToolServerConfig.AUTH_BLOCK_MS / MS}")
            }

            !verified(head.values(AUTHORIZATION)) -> {
                if (head.values(AUTHORIZATION).isNotEmpty()) limiter.failed()
                Refusal(UNAUTHORIZED, "WWW-Authenticate" to "Bearer")
            }

            head.target != PATH -> {
                Refusal(NOT_FOUND)
            }

            head.method != POST -> {
                Refusal(METHOD_NOT_ALLOWED, "Allow" to POST)
            }

            !json(head.joined(CONTENT_TYPE)) -> {
                Refusal(UNSUPPORTED_MEDIA_TYPE)
            }

            else -> {
                framed(head)
            }
        }

    private fun verified(values: List<String>): Boolean {
        val credentials = values.singleOrNull().orEmpty()
        val scheme = credentials.substringBefore(' ')
        val token = credentials.substringAfter(' ', "")
        return scheme.equals(BEARER, ignoreCase = true) && TokenDigest.wellFormed(token) && tokens.verify(token)
    }

    private fun json(type: String?): Boolean =
        type != null && type.substringBefore(';').trim(' ', '\t').equals(JSON, ignoreCase = true)

    private fun framed(head: HttpHead): Admission {
        val lengths = head.values(CONTENT_LENGTH)
        val length = lengths.singleOrNull()
        val encoded = head.values(TRANSFER_ENCODING).isNotEmpty()
        return when {
            encoded -> Refusal(if (lengths.isEmpty()) LENGTH_REQUIRED else BAD_REQUEST)
            lengths.isEmpty() -> Refusal(LENGTH_REQUIRED)
            length.isNullOrEmpty() || !length.all { it in '0'..'9' } -> Refusal(BAD_REQUEST)
            tooLarge(length) -> Refusal(CONTENT_TOO_LARGE)
            else -> Admitted(length.toInt())
        }
    }

    /** Whether [digits] is past the body limit; more digits than a Long holds are, unparsed. */
    private fun tooLarge(digits: String): Boolean =
        digits.trimStart('0').length > MAX_DIGITS || digits.toLong() > config.maxBodyBytes
}

private const val HOST = "host"
private const val ORIGIN = "origin"
private const val AUTHORIZATION = "authorization"
private const val CONTENT_TYPE = "content-type"
private const val CONTENT_LENGTH = "content-length"
private const val TRANSFER_ENCODING = "transfer-encoding"
private const val PATH = "/mcp"
private const val POST = "POST"
private const val BEARER = "Bearer"
private const val JSON = "application/json"
private const val MS = 1_000

/** More significant digits than a Long holds safely; the configured limit has far fewer. */
private const val MAX_DIGITS = 18
