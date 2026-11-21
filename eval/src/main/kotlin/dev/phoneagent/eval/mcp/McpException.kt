package dev.phoneagent.eval.mcp

import java.io.IOException

/**
 * An MCP exchange that gave no usable answer: the connection failed, the server refused the
 * request, or what came back is not an answer to it. The message names what went wrong, never the
 * token.
 */
internal open class McpException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * The server answered the request with a JSON-RPC error, or refused it before (HTTP [status] without
 * an error object: [code] is `null`).
 *
 * @property status the HTTP status.
 * @property code the JSON-RPC error code, or `null`.
 */
internal class McpRefused(
    val status: Int,
    val code: Int?,
    message: String,
) : McpException("refused with HTTP $status${code?.let { ", JSON-RPC $it" }.orEmpty()}: $message")
