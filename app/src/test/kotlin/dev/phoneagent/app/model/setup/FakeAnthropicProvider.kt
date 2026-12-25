package dev.phoneagent.app.model.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An Anthropic Messages server on loopback for "test and save": `GET /v1/models`, and a trial that
 * calls the tool with the token it was asked for, under any path the address adds. [listingStatus]
 * and [trialStatus] make either step fail with an Anthropic error body; [trialBody] answers the
 * trial with a body of its own.
 */
internal class FakeAnthropicProvider : AutoCloseable {
    private val server = MockWebServer()

    @Volatile var listingStatus: Int = 200

    @Volatile var trialStatus: Int = 200

    /** The event stream that answers a trial instead of the tool call, or `null`. */
    @Volatile var trialBody: String? = null

    /**
     * A body written as it is sent ([StreamedLine]) that answers a trial instead of the tool call
     * and of [trialBody], or `null`. It is sent to its end: [holdTrialEnds] does not hold it back.
     */
    @Volatile var trialStream: MockResponseBody? = null

    /** As [FakeProvider.holdTrialEnds]: a trial's reply has its end held back until [close]. */
    @Volatile var holdTrialEnds: Boolean = false

    private val heldEnds = HeldEnds()

    @Volatile var listing: String =
        """{"data":[{"id":"gateway-main","max_input_tokens":200000,""" +
            """"capabilities":{"image_input":{"supported":true}}},""" +
            """{"id":"gateway-light","max_input_tokens":32000}],"has_more":false}"""

    /** Every request: method, path, `x-api-key`, `anthropic-beta` and the model asked for. */
    val requests: MutableList<Seen> = CopyOnWriteArrayList()

    data class Seen(
        val method: String,
        val path: String,
        val apiKey: String?,
        val betas: String?,
        val model: String?,
    )

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
            }
        server.start(InetAddress.getByName(LOOPBACK), 0)
    }

    /** Dials the address the server bound, even if IPv6 loopback has a listener on the same port. */
    val baseUrl: String get() = "http://$LOOPBACK:${server.port}"

    private fun answer(request: RecordedRequest): MockResponse {
        val sent = request.body?.utf8()?.let { Json.parseToJsonElement(it).jsonObject }
        requests +=
            Seen(
                request.method,
                request.url.encodedPath,
                request.headers["x-api-key"],
                request.headers["anthropic-beta"],
                sent?.get("model")?.jsonPrimitive?.content,
            )
        return when {
            request.url.encodedPath.endsWith("/v1/models") && listingStatus != OK -> {
                error(listingStatus, "authentication_error", "invalid x-api-key ${request.headers["x-api-key"]}")
            }

            request.url.encodedPath.endsWith("/v1/models") -> {
                MockResponse
                    .Builder()
                    .setHeader("Content-Type", "application/json")
                    .body(listing)
                    .build()
            }

            trialStatus != OK -> {
                error(trialStatus, "not_found_error", "model: no such model")
            }

            else -> {
                trial(tokenOf(checkNotNull(sent)))
            }
        }
    }

    /** The token in the trial prompt (`Call confirm_connection with token "pa-…".`). */
    private fun tokenOf(sent: JsonObject): String {
        val content = sent["messages"]!!.jsonArray.last().jsonObject["content"]!!
        val prompt =
            if (content is JsonPrimitive) content.content else content.jsonArray.joinToString("", transform = ::textOf)
        return Regex("token \"([^\"]+)\"").find(prompt)!!.groupValues[1]
    }

    private fun textOf(block: JsonElement): String =
        block.jsonObject["text"]
            ?.jsonPrimitive
            ?.content
            .orEmpty()

    private fun trial(token: String): MockResponse {
        trialStream?.let {
            return MockResponse
                .Builder()
                .setHeader(
                    "Content-Type",
                    "text/event-stream",
                ).body(it)
                .build()
        }
        val args = buildJsonObject { put("token", token) }.toString()
        val events =
            listOf(
                "message_start" to """{"type":"message_start","message":{"id":"msg_1","content":[]}}""",
                "content_block_start" to
                    """{"type":"content_block_start","index":0,"content_block":""" +
                    """{"type":"tool_use","id":"toolu_1","name":"confirm_connection","input":{}}}""",
                "content_block_delta" to
                    """{"type":"content_block_delta","index":0,""" +
                    """"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(args)}}}""",
                "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
                "message_stop" to """{"type":"message_stop"}""",
            )
        val sse = trialBody ?: events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" }
        return if (holdTrialEnds) {
            heldEnds.reply("text/event-stream", sse)
        } else {
            MockResponse
                .Builder()
                .setHeader("Content-Type", "text/event-stream")
                .body(sse)
                .build()
        }
    }

    private fun error(
        status: Int,
        type: String,
        message: String,
    ): MockResponse =
        MockResponse
            .Builder()
            .code(status)
            .setHeader("Content-Type", "application/json")
            .body(
                buildJsonObject {
                    put("type", "error")
                    put(
                        "error",
                        buildJsonObject {
                            put("type", type)
                            put("message", message)
                        },
                    )
                }.toString(),
            ).build()

    override fun close() {
        heldEnds.close()
        server.close()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val OK = 200
    }
}
