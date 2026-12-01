package dev.phoneagent.core.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The answers [McpDispatcher] writes, per protocol revision. Modern results (2026-07-28) carry
 * `resultType` and the server's `_meta` identity, and list results carry caching hints; legacy
 * results carry none of these, as their schemas do not.
 */
internal class McpResults(
    private val server: Implementation,
    private val instructions: String,
    tools: List<McpTool>,
) {
    private val toolArray: JsonArray = buildJsonArray { tools.forEach { add(it.toJson()) } }

    /** A 200 answer to [id] with [result], completed for [version]. */
    fun ok(
        id: JsonRpcId,
        version: McpVersion,
        result: JsonObject,
    ): McpOutcome.Reply = McpOutcome.Reply(HTTP_OK, JsonRpc.result(id, complete(version, result)))

    /** An error answer to [id] with [status]. */
    fun error(
        status: Int,
        id: JsonRpcId?,
        code: Int,
        message: String,
    ): McpOutcome.Reply = McpOutcome.Reply(status, JsonRpc.error(id, JsonRpcError(code, message)))

    /** `HeaderMismatch` (400): [what] is wrong with the MCP headers. */
    fun mismatch(
        id: JsonRpcId,
        what: String,
    ): McpOutcome.Reply = error(HTTP_BAD_REQUEST, id, JsonRpcError.HEADER_MISMATCH, "Header mismatch: $what")

    /** INVALID_PARAMS (200): [what] is wrong with the parameters. */
    fun invalidParams(
        id: JsonRpcId,
        what: String,
    ): McpOutcome.Reply = error(HTTP_OK, id, JsonRpcError.INVALID_PARAMS, "Invalid params: $what")

    /** `UnsupportedProtocolVersion` for [requested] (400); [id] is `null` for a notification. */
    fun unsupported(
        id: JsonRpcId?,
        requested: String,
    ): McpOutcome.Reply {
        val data =
            buildJsonObject {
                put("supported", SUPPORTED)
                put("requested", requested)
            }
        val error = JsonRpcError(JsonRpcError.UNSUPPORTED_PROTOCOL_VERSION, "Unsupported protocol version", data)
        return McpOutcome.Reply(HTTP_BAD_REQUEST, JsonRpc.error(id, error))
    }

    /** `server/discover` (modern only). */
    fun discover(): JsonObject =
        buildJsonObject {
            put("supportedVersions", SUPPORTED)
            put("capabilities", CAPABILITIES)
            put("instructions", instructions)
            cacheHints()
        }

    /** `initialize` (legacy only), agreeing on [version]. */
    fun initialize(version: McpVersion): JsonObject =
        buildJsonObject {
            put("protocolVersion", version.wire)
            put("capabilities", CAPABILITIES)
            put("serverInfo", server.toJson())
            put("instructions", instructions)
        }

    /** `tools/list` for [version]: every tool, one page. */
    fun toolList(version: McpVersion): JsonObject =
        buildJsonObject {
            put("tools", toolArray)
            if (version.modern) cacheHints()
        }

    /** [result] as [version] sends it. */
    fun complete(
        version: McpVersion,
        result: JsonObject,
    ): JsonObject {
        if (!version.modern) return result
        val meta = (result[META] as? JsonObject).orEmpty() + (SERVER_INFO to server.toJson())
        return JsonObject(mapOf(RESULT_TYPE to COMPLETE) + result + (META to JsonObject(meta)))
    }

    private fun JsonObjectBuilder.cacheHints() {
        put("ttlMs", TTL_MS)
        put("cacheScope", "private")
    }

    companion object {
        const val HTTP_OK: Int = 200
        const val HTTP_BAD_REQUEST: Int = 400
        const val HTTP_NOT_FOUND: Int = 404

        /** How long a client may keep the tool list and discovery: they change only with the app. */
        const val TTL_MS: Long = 24L * 60 * 60 * 1000
    }
}

private const val META = "_meta"
private const val RESULT_TYPE = "resultType"
private const val SERVER_INFO = "io.modelcontextprotocol/serverInfo"
private val COMPLETE = JsonPrimitive("complete")
private val SUPPORTED = JsonArray(McpVersion.entries.map { JsonPrimitive(it.wire) })
private val CAPABILITIES = buildJsonObject { put("tools", JsonObject(emptyMap())) }
