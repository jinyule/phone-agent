package dev.phoneagent.core.protocol

import dev.phoneagent.core.protocol.McpResults.Companion.HTTP_BAD_REQUEST
import dev.phoneagent.core.protocol.McpResults.Companion.HTTP_NOT_FOUND
import dev.phoneagent.core.protocol.McpResults.Companion.HTTP_OK
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The MCP server's request handling, transport-neutral and stateless: one POST in, one
 * [McpOutcome] out (ADR 2026-11-13-toolserver; phase1 §8). Running a call is the transport's.
 *
 * Which revision serves a request:
 * - `initialize` (unless the version header names a modern revision) opens a legacy exchange:
 *   it agrees on the client's version when it is a served legacy one, else on 2025-11-25. No
 *   session id is minted. Its `capabilities` and `clientInfo`, required objects in the legacy
 *   schema, are checked though unused (else INVALID_PARAMS).
 * - Otherwise the `MCP-Protocol-Version` header decides: a served modern version gets the
 *   2026-07-28 checks; a served legacy one is answered as that revision, unless the request
 *   carries the modern `_meta` (`io.modelcontextprotocol/protocolVersion`), which selects the
 *   stateless revision (2026-07-28 §Versioning) and so mismatches the header (400
 *   `HeaderMismatch`); a missing header is a `HeaderMismatch` and any other value
 *   `UnsupportedProtocolVersion` (both 400, naming the served versions).
 *
 * Modern requests must carry `_meta` with `io.modelcontextprotocol/protocolVersion` equal to the
 * header and `io.modelcontextprotocol/clientCapabilities` (else 400 INVALID_PARAMS), an `Mcp-Method`
 * header equal to the method, and for `tools/call` an `Mcp-Name` header equal to `params.name`
 * after decoding (else 400 `HeaderMismatch`). Unknown methods are 404 there (`ping` and
 * `initialize` included: the revision removed them) and 200 in legacy exchanges.
 *
 * Served: `server/discover` (modern), `initialize` and `ping` (legacy), `tools/list` (one page; a
 * cursor is INVALID_PARAMS), `tools/call` of a listed tool (any other name is INVALID_PARAMS, as
 * are a non-object `arguments` and a progress token that is neither a string nor an integer). A
 * token of the right type past this server's id limits ([JsonRpcId]) gets no progress, and the
 * call runs: the receiver "is not obligated to provide these notifications" (Progress).
 * Notifications get 202, but one whose version header names a version not served is 400
 * `UnsupportedProtocolVersion` without an id (2025-11-25 and 2025-06-18 §Protocol Version Header:
 * MUST, for every request after the handshake); one without the header is taken. A legacy
 * `notifications/cancelled` naming a request becomes [McpOutcome.Cancel].
 * Error messages are fixed texts; none quotes a client value but the version it asked for.
 */
public class McpDispatcher(
    tools: List<McpTool>,
    instructions: String,
    server: Implementation,
) {
    /**
     * What `tools/list` lists, in its order; a `tools/call` may name only these. A copy of the
     * list the dispatcher was made with: changing that list later changes nothing here, so what
     * the server checks ([dev.phoneagent.core.protocol.http.ToolServer]) is what is served.
     */
    internal val tools: List<McpTool> = tools.toList()
    private val names: Set<String> = this.tools.map { it.def.name }.toSet()
    private val results = McpResults(server, instructions, this.tools)

    init {
        require(names.size == this.tools.size) { "tool names must be unique" }
    }

    /** What to do with [post]. */
    public fun handle(post: McpPost): McpOutcome =
        when (val parsed = JsonRpc.parse(post.body)) {
            is JsonRpcParse.Invalid -> {
                McpOutcome.Reply(HTTP_BAD_REQUEST, JsonRpc.error(parsed.id, parsed.error))
            }

            is JsonRpcParse.Valid -> {
                when (val message = parsed.message) {
                    is JsonRpcMessage.Notification -> notification(message, post)
                    is JsonRpcMessage.Request -> request(message, post)
                }
            }
        }

    /** The answer to [call] (200), as its revision writes it. */
    public fun callResult(
        call: McpOutcome.Call,
        result: CallToolResult,
    ): String = JsonRpc.result(call.id, results.complete(call.version, result.toJson()))

    /** An error answer to [call]. */
    public fun callError(
        call: McpOutcome.Call,
        error: JsonRpcError,
    ): String = JsonRpc.error(call.id, error)

    private fun notification(
        message: JsonRpcMessage.Notification,
        post: McpPost,
    ): McpOutcome {
        val header = post.protocolVersion
        val version = header?.let(McpVersion::of)
        if (header != null && version == null) return results.unsupported(null, header)
        val legacy = version?.modern == false
        val requestId = message.params?.get("requestId")?.let(JsonRpc::idOf)
        val cancels = legacy && message.method == CANCELLED && requestId != null
        return if (cancels) McpOutcome.Cancel(requestId) else McpOutcome.Accepted
    }

    private fun request(
        request: JsonRpcMessage.Request,
        post: McpPost,
    ): McpOutcome {
        val header = post.protocolVersion
        val version = header?.let(McpVersion::of)
        return when {
            request.method == INITIALIZE && version?.modern != true -> initialize(request)
            header == null -> results.mismatch(request.id, "MCP-Protocol-Version is missing; served: $SERVED")
            version == null -> results.unsupported(request.id, header)
            version.modern -> modern(request, post, version)
            request.carriesModernMeta() -> results.mismatch(request.id, "MCP-Protocol-Version does not match _meta")
            else -> legacy(request, version)
        }
    }

    /** The request declares its version the stateless revision's way, in `_meta`. */
    private fun JsonRpcMessage.Request.carriesModernMeta(): Boolean =
        (params?.get(META) as? JsonObject)?.containsKey(PROTOCOL_VERSION) == true

    private fun initialize(request: JsonRpcMessage.Request): McpOutcome {
        val params = request.params ?: JsonObject(emptyMap())
        val asked = params["protocolVersion"].string()
        return when {
            asked == null -> {
                results.invalidParams(request.id, "params.protocolVersion must be a string")
            }

            params["capabilities"] !is JsonObject -> {
                results.invalidParams(request.id, "params.capabilities must be an object")
            }

            params["clientInfo"] !is JsonObject -> {
                results.invalidParams(request.id, "params.clientInfo must be an object")
            }

            else -> {
                val agreed = McpVersion.of(asked)?.takeIf { !it.modern } ?: McpVersion.V2025_11_25
                results.ok(request.id, agreed, results.initialize(agreed))
            }
        }
    }

    private fun modern(
        request: JsonRpcMessage.Request,
        post: McpPost,
        version: McpVersion,
    ): McpOutcome {
        val meta = request.params?.get(META) as? JsonObject
        val declared = meta?.get(PROTOCOL_VERSION).string()
        return when {
            meta == null || declared == null || meta[CLIENT_CAPABILITIES] !is JsonObject -> {
                results.error(HTTP_BAD_REQUEST, request.id, JsonRpcError.INVALID_PARAMS, MISSING_META)
            }

            declared != version.wire -> {
                results.mismatch(request.id, "MCP-Protocol-Version does not match _meta")
            }

            post.method != request.method -> {
                results.mismatch(request.id, "Mcp-Method is missing or does not match the method")
            }

            request.method == DISCOVER -> {
                results.ok(request.id, version, results.discover())
            }

            request.method == TOOLS_LIST -> {
                list(request, version)
            }

            request.method == TOOLS_CALL -> {
                call(request, version, meta, post.name)
            }

            else -> {
                results.error(HTTP_NOT_FOUND, request.id, JsonRpcError.METHOD_NOT_FOUND, METHOD_UNKNOWN)
            }
        }
    }

    private fun legacy(
        request: JsonRpcMessage.Request,
        version: McpVersion,
    ): McpOutcome =
        when (request.method) {
            PING -> results.ok(request.id, version, JsonObject(emptyMap()))
            TOOLS_LIST -> list(request, version)
            TOOLS_CALL -> call(request, version, request.params?.get(META) as? JsonObject, nameHeader = null)
            else -> results.error(HTTP_OK, request.id, JsonRpcError.METHOD_NOT_FOUND, METHOD_UNKNOWN)
        }

    private fun list(
        request: JsonRpcMessage.Request,
        version: McpVersion,
    ): McpOutcome {
        val cursor = request.params?.get("cursor")
        if (cursor != null &&
            cursor != JsonNull
        ) {
            return results.invalidParams(request.id, "this server does not paginate")
        }
        return results.ok(request.id, version, results.toolList(version))
    }

    /** [nameHeader] is checked only in a modern request: legacy ones have no such header. */
    private fun call(
        request: JsonRpcMessage.Request,
        version: McpVersion,
        meta: JsonObject?,
        nameHeader: String?,
    ): McpOutcome {
        val name = request.params?.get("name").string()
        val arguments = request.params?.get("arguments")
        val token = meta?.get(PROGRESS_TOKEN)
        return when {
            name == null -> {
                results.invalidParams(request.id, "params.name must be a string")
            }

            version.modern && nameHeader?.let(HeaderValues::decode) != name -> {
                results.mismatch(request.id, "Mcp-Name is missing or does not match params.name")
            }

            arguments != null && arguments !is JsonObject -> {
                results.invalidParams(request.id, "params.arguments must be an object")
            }

            token != null && !token.isStringOrInteger() -> {
                results.invalidParams(request.id, "progressToken must be a string or an integer")
            }

            name !in names -> {
                results.invalidParams(request.id, "Unknown tool")
            }

            else -> {
                val args = arguments ?: NO_ARGUMENTS
                McpOutcome.Call(
                    request.id,
                    version,
                    name,
                    args,
                    token?.let(JsonRpc::idOf),
                    Implementation.ofClient(meta?.get(CLIENT_INFO)),
                )
            }
        }
    }
}

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private const val INITIALIZE = "initialize"
private const val PING = "ping"
private const val DISCOVER = "server/discover"
private const val TOOLS_LIST = "tools/list"
private const val TOOLS_CALL = "tools/call"
private const val CANCELLED = "notifications/cancelled"

/** A string, or an integer written as one (no fraction, no exponent), whatever its length. */
private fun JsonElement.isStringOrInteger(): Boolean {
    val primitive = this as? JsonPrimitive ?: return false
    return primitive.isString || primitive.content.removePrefix("-").all { it in '0'..'9' }
}

private const val META = McpPost.META
private const val PROTOCOL_VERSION = McpPost.META_VERSION
private const val CLIENT_CAPABILITIES = McpPost.META_CAPABILITIES
private const val CLIENT_INFO = McpPost.META_CLIENT
private const val PROGRESS_TOKEN = McpPost.PROGRESS_TOKEN
private const val METHOD_UNKNOWN = "Method not found"
private const val MISSING_META =
    "Invalid params: _meta needs io.modelcontextprotocol/protocolVersion and io.modelcontextprotocol/clientCapabilities"
private val SERVED = McpVersion.entries.joinToString(", ") { it.wire }
private val NO_ARGUMENTS = JsonObject(emptyMap())
