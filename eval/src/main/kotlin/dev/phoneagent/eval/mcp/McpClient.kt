package dev.phoneagent.eval.mcp

import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.Implementation
import dev.phoneagent.core.protocol.McpVersion
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * What `server/discover` says.
 *
 * @property versions the protocol versions the server speaks.
 * @property instructions what it tells a model about its tools.
 */
internal data class Discovery(
    val versions: List<String>,
    val instructions: String,
)

/**
 * A client of the phone's MCP server ([endpoint], `http://127.0.0.1:<port>/mcp`) in the stateless
 * revision [MCP_VERSION]: every request a `POST` with the
 * revision's `_meta` (version, capabilities, [info]) and its headers (`MCP-Protocol-Version`,
 * `Mcp-Method`, `Mcp-Name` for a call), the token as `Authorization: Bearer`. An answer is JSON or
 * an event stream, read by [McpAnswers], which checks its shape. Giving a call up (its coroutine
 * cancelled) closes the connection, which is how the revision cancels. Blocking I/O runs on [io].
 */
internal class McpClient(
    private val endpoint: HttpUrl,
    private val token: Secret,
    private val http: OkHttpClient,
    private val io: CoroutineDispatcher,
    private val info: Implementation = EVAL_CLIENT,
) {
    private val ids = AtomicLong()

    /** `server/discover`; fails unless the server speaks [MCP_VERSION]. */
    suspend fun discover(): Discovery = McpAnswers.discovery(request(DISCOVER, JsonObject(emptyMap())))

    /** `tools/list`: the tools as the server describes them, in its order. */
    suspend fun tools(): List<JsonObject> = McpAnswers.tools(request(TOOLS_LIST, JsonObject(emptyMap())))

    /** `tools/call` of [name] with [arguments]: the result as the server sent it. */
    suspend fun call(
        name: String,
        arguments: JsonObject,
    ): CallToolResult {
        val params =
            buildJsonObject {
                put("name", name)
                put("arguments", arguments)
            }
        return McpAnswers.called(request(TOOLS_CALL, params, name))
    }

    private suspend fun request(
        method: String,
        params: JsonObject,
        name: String? = null,
    ): JsonObject {
        val id = ids.incrementAndGet()
        val meta =
            buildJsonObject {
                put(PROTOCOL_VERSION, MCP_VERSION.wire)
                put(CLIENT_CAPABILITIES, JsonObject(emptyMap()))
                put(CLIENT_INFO, info.toJson())
            }
        val body =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", JsonObject(mapOf("_meta" to meta) + params))
            }
        val request =
            Request
                .Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${token.reveal()}")
                .header("Accept", "application/json, text/event-stream")
                .header(VERSION_HEADER, MCP_VERSION.wire)
                .header(METHOD_HEADER, method)
                .apply { if (name != null) header(NAME_HEADER, headerValue(name)) }
                .post(body.toString().toRequestBody(JSON))
                .build()
        return McpAnswers.result(exchange(http.newCall(request), id))
    }

    /**
     * The message answering request [id] on [call], read on [io]. Cancelling the caller cancels
     * the call, which closes its connection.
     */
    private suspend fun exchange(
        call: Call,
        id: Long,
    ): JsonObject =
        coroutineScope {
            val closer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
            try {
                withContext(io) { call.execute().use { McpAnswers.answering(it, id) } }
            } catch (failed: IOException) {
                // A call its caller gave up fails as "Canceled": the caller sees its own cancellation instead.
                currentCoroutineContext().ensureActive()
                throw failed
            } finally {
                closer.cancel()
            }
        }
}

/** The revision spoken. */
internal val MCP_VERSION: McpVersion = McpVersion.V2026_07_28

/** What the harness says it is. */
internal val EVAL_CLIENT: Implementation = Implementation("phoneagent-eval", "1")

/**
 * [value] as an MCP header value (2026-07-28 §Value Encoding): itself when it is visible ASCII,
 * spaces and tabs and does not look encoded, else `=?base64?<its UTF-8 in base64>?=`.
 */
internal fun headerValue(value: String): String {
    val visible = value.all { it == '\t' || it in ' '..'~' }
    val looksEncoded = value.startsWith(ENCODED_START) && value.endsWith(ENCODED_END)
    if (visible && !looksEncoded) return value
    return ENCODED_START + Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8)) + ENCODED_END
}

private val JSON = "application/json".toMediaType()
private const val DISCOVER = "server/discover"
private const val TOOLS_LIST = "tools/list"
private const val TOOLS_CALL = "tools/call"
private const val VERSION_HEADER = "MCP-Protocol-Version"
private const val METHOD_HEADER = "Mcp-Method"
private const val NAME_HEADER = "Mcp-Name"
private const val PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
private const val CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
private const val CLIENT_INFO = "io.modelcontextprotocol/clientInfo"
private const val ENCODED_START = "=?base64?"
private const val ENCODED_END = "?="
