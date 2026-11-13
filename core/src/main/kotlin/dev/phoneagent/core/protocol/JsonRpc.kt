package dev.phoneagent.core.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A JSON-RPC request id (MCP 2026-07-28 basic §Requests): a string or an integer, never `null`.
 * An answer carries it back as it came.
 */
public sealed interface JsonRpcId {
    /** The id as JSON. */
    public fun toJson(): JsonPrimitive

    /**
     * An integer id.
     *
     * @property value the id; JSON integers outside the range of a Long are not accepted.
     */
    public data class Numeric(
        val value: Long,
    ) : JsonRpcId {
        override fun toJson(): JsonPrimitive = JsonPrimitive(value)
    }

    /**
     * A string id.
     *
     * @property value the id, at most [MAX_LENGTH] characters.
     */
    public data class Text(
        val value: String,
    ) : JsonRpcId {
        init {
            require(
                value.length <= MAX_LENGTH,
            ) { "a string id has at most $MAX_LENGTH characters, got ${value.length}" }
        }

        override fun toJson(): JsonPrimitive = JsonPrimitive(value)
    }

    /** Limits. */
    public companion object {
        /** Longest string id accepted; longer ones make the request invalid. */
        public const val MAX_LENGTH: Int = 128
    }
}

/** A JSON-RPC message a client may send: a request or a notification. */
public sealed interface JsonRpcMessage {
    /** The method name, as sent. */
    public val method: String

    /** The parameters, or `null` when the message has none. */
    public val params: JsonObject?

    /**
     * A request, answered with a result or an error carrying [id].
     *
     * @property id the request id.
     */
    public data class Request(
        val id: JsonRpcId,
        override val method: String,
        override val params: JsonObject?,
    ) : JsonRpcMessage

    /** A notification: never answered. */
    public data class Notification(
        override val method: String,
        override val params: JsonObject?,
    ) : JsonRpcMessage
}

/**
 * A JSON-RPC error object. [message] is a fixed text: never a client value or an exception text.
 *
 * @property code one of the codes below.
 * @property message what went wrong.
 * @property data structured detail, or `null`.
 */
public data class JsonRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
) {
    /** The error object as JSON. */
    public fun toJson(): JsonObject =
        buildJsonObject {
            put("code", code)
            put("message", message)
            if (data != null) put("data", data)
        }

    /** Codes this server sends (MCP 2026-07-28 basic §Error Codes); none from the legacy range -32000..-32019. */
    public companion object {
        /** The body is not JSON. */
        public const val PARSE_ERROR: Int = -32700

        /** The body is JSON but not a request or notification this server takes. */
        public const val INVALID_REQUEST: Int = -32600

        /** No such method. */
        public const val METHOD_NOT_FOUND: Int = -32601

        /** Parameters missing or malformed, including the required request `_meta` and an unknown tool. */
        public const val INVALID_PARAMS: Int = -32602

        /** The server failed; the message says nothing more. */
        public const val INTERNAL_ERROR: Int = -32603

        /** An MCP header is missing, malformed, or does not match the body (`HeaderMismatch`). */
        public const val HEADER_MISMATCH: Int = -32020

        /** The requested protocol version is not served (`UnsupportedProtocolVersion`). */
        public const val UNSUPPORTED_PROTOCOL_VERSION: Int = -32022
    }
}

/** What [JsonRpc.parse] found in a body. */
public sealed interface JsonRpcParse {
    /**
     * A well-formed request or notification.
     *
     * @property message the message.
     */
    public data class Valid(
        val message: JsonRpcMessage,
    ) : JsonRpcParse

    /**
     * Not one: answer [error], with [id] when it could be read.
     *
     * @property id the request id, or `null`.
     * @property error why the body was rejected.
     */
    public data class Invalid(
        val id: JsonRpcId?,
        val error: JsonRpcError,
    ) : JsonRpcParse
}

/**
 * JSON-RPC 2.0 framing at the HTTP boundary: reading one message from a body and writing answers.
 *
 * A body is one JSON object: a request (`id` a string of at most [JsonRpcId.MAX_LENGTH] characters
 * or an integer within a Long; never `null`, a fraction, an exponent or a boolean) or a
 * notification (no `id`), with a string `method` and `params` absent or an object. Rejected:
 * text that is not strict JSON (PARSE_ERROR); nesting deeper than [MAX_DEPTH] and an object with
 * a repeated key, both found by a linear scan before parsing; arrays (batches were removed in MCP
 * 2025-06-18), responses (the server never asks), and any other shape (INVALID_REQUEST). Members
 * this server does not know are ignored.
 */
public object JsonRpc {
    /** Deepest nesting of objects and arrays accepted. */
    public const val MAX_DEPTH: Int = 64

    private const val VERSION = "2.0"
    private const val ID_RULE = "id must be a string of at most ${JsonRpcId.MAX_LENGTH} characters or an integer"
    private val PARSE_FAILED = JsonRpcError(JsonRpcError.PARSE_ERROR, "Parse error")

    /** Reads the one message in [body]. */
    public fun parse(body: String): JsonRpcParse {
        val shape = JsonShape.scan(body, MAX_DEPTH)
        val element = shape?.let { parseJson(body) }
        return when {
            shape == null -> invalid(null, "nesting deeper than $MAX_DEPTH")
            element == null -> JsonRpcParse.Invalid(null, PARSE_FAILED)
            !shape.matches(element) -> invalid(null, "an object repeats a key")
            element !is JsonObject -> invalid(null, "the body must be one JSON object, not a batch")
            else -> message(element)
        }
    }

    /** The answer to request [id] with [result]. */
    public fun result(
        id: JsonRpcId,
        result: JsonObject,
    ): String =
        buildJsonObject {
            put("jsonrpc", VERSION)
            put("id", id.toJson())
            put("result", result)
        }.toString()

    /** An error answer; without an id when [id] is `null` (it could not be read). */
    public fun error(
        id: JsonRpcId?,
        error: JsonRpcError,
    ): String =
        buildJsonObject {
            put("jsonrpc", VERSION)
            if (id != null) put("id", id.toJson())
            put("error", error.toJson())
        }.toString()

    /** A notification from the server. */
    public fun notification(
        method: String,
        params: JsonObject,
    ): String =
        buildJsonObject {
            put("jsonrpc", VERSION)
            put("method", method)
            put("params", params)
        }.toString()

    private fun message(message: JsonObject): JsonRpcParse {
        val idElement = message["id"]
        val id = idElement?.let(::idOf)
        return when {
            idElement != null && id == null -> invalid(null, ID_RULE)
            message["jsonrpc"] != JsonPrimitive(VERSION) -> invalid(id, "jsonrpc must be \"2.0\"")
            else -> framed(id, message)
        }
    }

    private fun framed(
        id: JsonRpcId?,
        message: JsonObject,
    ): JsonRpcParse {
        val method = (message["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val params = message["params"]
        val paramsObject = params as? JsonObject
        return when {
            method == null && ("result" in message || "error" in message) -> invalid(id, "responses are not accepted")
            method == null -> invalid(id, "method must be a string")
            params != null && paramsObject == null -> invalid(id, "params must be an object")
            id == null -> JsonRpcParse.Valid(JsonRpcMessage.Notification(method, paramsObject))
            else -> JsonRpcParse.Valid(JsonRpcMessage.Request(id, method, paramsObject))
        }
    }

    private fun parseJson(body: String): JsonElement? =
        try {
            Json.parseToJsonElement(body)
        } catch (
            @Suppress("SwallowedException") malformed: SerializationException, // The answer is a fixed parse error.
        ) {
            null
        }

    /** [element] as an id: a string of at most [JsonRpcId.MAX_LENGTH] characters or an integer within a Long. */
    internal fun idOf(element: JsonElement): JsonRpcId? {
        val primitive = element as? JsonPrimitive ?: return null
        return if (primitive.isString) {
            primitive.content.takeIf { it.length <= JsonRpcId.MAX_LENGTH }?.let(JsonRpcId::Text)
        } else {
            // A JSON null, a boolean, a fraction or an exponent does not read as a Long; neither does an overflow.
            primitive.content.toLongOrNull()?.let(JsonRpcId::Numeric)
        }
    }

    private fun invalid(
        id: JsonRpcId?,
        message: String,
    ): JsonRpcParse.Invalid =
        JsonRpcParse.Invalid(id, JsonRpcError(JsonRpcError.INVALID_REQUEST, "Invalid request: $message"))
}
