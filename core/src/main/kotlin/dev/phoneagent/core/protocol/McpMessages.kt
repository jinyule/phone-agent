package dev.phoneagent.core.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One POST to the MCP endpoint, after the transport has checked everything about it but the body:
 * host, origin, token, method, path, content type and size. Header values come with surrounding
 * whitespace removed, `null` when the header is absent.
 *
 * @property protocolVersion the [VERSION_HEADER] header.
 * @property method the [METHOD_HEADER] header.
 * @property name the [NAME_HEADER] header, possibly base64-encoded.
 * @property body the body, UTF-8 decoded.
 */
public data class McpPost(
    val protocolVersion: String?,
    val method: String?,
    val name: String?,
    val body: String,
) {
    /**
     * The names a request is written with, as the server reads them: a client built on
     * them is served. Header names are matched without regard to case.
     */
    public companion object {
        /** The header naming the request's protocol revision. */
        public const val VERSION_HEADER: String = "MCP-Protocol-Version"

        /** The header repeating the JSON-RPC method (modern revisions). */
        public const val METHOD_HEADER: String = "Mcp-Method"

        /** The header repeating `params.name` of a `tools/call` (modern revisions). */
        public const val NAME_HEADER: String = "Mcp-Name"

        /** The request's metadata object in `params`. */
        public const val META: String = "_meta"

        /** The [META] key of the protocol revision, equal to [VERSION_HEADER] (modern revisions). */
        public const val META_VERSION: String = "io.modelcontextprotocol/protocolVersion"

        /** The [META] key of the client's capabilities, an object (modern revisions). */
        public const val META_CAPABILITIES: String = "io.modelcontextprotocol/clientCapabilities"

        /** The [META] key of the client's self-description, an `Implementation` object (modern revisions). */
        public const val META_CLIENT: String = "io.modelcontextprotocol/clientInfo"

        /** The [META] key of the progress token of a `tools/call`, a string or an integer. */
        public const val PROGRESS_TOKEN: String = "progressToken"
    }
}

/** What to do with a POST ([McpDispatcher.handle]). */
public sealed interface McpOutcome {
    /**
     * Answer now: [body], a JSON-RPC message, as `application/json` with [status].
     *
     * @property status the HTTP status.
     * @property body the JSON-RPC answer.
     */
    public data class Reply(
        val status: Int,
        val body: String,
    ) : McpOutcome

    /** A notification taken (or ignored): 202 without a body. */
    public data object Accepted : McpOutcome

    /**
     * A legacy `notifications/cancelled`: 202 without a body, and the request [requestId] is
     * cancelled if it still runs. Modern clients cancel by closing the response stream instead.
     *
     * @property requestId the request to cancel.
     */
    public data class Cancel(
        val requestId: JsonRpcId,
    ) : McpOutcome

    /**
     * A well-formed `tools/call` of a listed tool, for the transport to run. Its answer is
     * [McpDispatcher.callResult] or [McpDispatcher.callError].
     *
     * @property id the request id.
     * @property version the protocol version the request was made in.
     * @property tool the tool name, one `tools/list` shows.
     * @property arguments the arguments, not yet checked against the tool's schema (the loop does).
     * @property progressToken the `_meta.progressToken` (a string or an integer), or `null`: progress
     *   notifications go only to a request that has one. A token past the [JsonRpcId] limits is
     *   `null` too.
     * @property client the caller's self-description from the request `_meta`, cleaned for display;
     *   `null` when it sent none (legacy requests never carry one).
     */
    public data class Call(
        val id: JsonRpcId,
        val version: McpVersion,
        val tool: String,
        val arguments: JsonObject,
        val progressToken: JsonRpcId?,
        val client: Implementation?,
    ) : McpOutcome
}

/**
 * MCP `Implementation`: the name and version of a server or client. A client's is self-reported
 * and only ever displayed or logged, never trusted.
 *
 * @property name the name.
 * @property version the version.
 */
public data class Implementation(
    val name: String,
    val version: String,
) {
    /** The `Implementation` object. */
    public fun toJson(): JsonObject =
        buildJsonObject {
            put("name", name)
            put("version", version)
        }

    /** Reading a client's. */
    public companion object {
        /** Longest name or version kept from a client; the rest is cut. */
        public const val MAX_LENGTH: Int = 64

        /**
         * The client's self-description [element], or `null` unless it is an object with a string
         * `name`. Control and format characters are dropped (no line breaks or bidi overrides
         * reach the log or the screen), then each field is cut to [MAX_LENGTH] characters without
         * splitting a surrogate pair; a missing version is empty.
         */
        public fun ofClient(element: JsonElement?): Implementation? {
            val info = element as? JsonObject
            val name = info?.get("name").stringOrNull()
            return if (info == null ||
                name == null
            ) {
                null
            } else {
                Implementation(clean(name), clean(info["version"].stringOrNull().orEmpty()))
            }
        }

        private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun clean(text: String): String {
            val shown = text.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
            if (shown.length <= MAX_LENGTH) return shown
            val cut = shown.take(MAX_LENGTH)
            return if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut
        }
    }
}
