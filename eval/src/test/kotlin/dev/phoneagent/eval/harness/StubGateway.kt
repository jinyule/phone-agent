package dev.phoneagent.eval.harness

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.net.InetAddress

/** What the stub model does in one step. */
internal sealed interface StubTurn {
    /** Answers [text], which ends the turn. */
    data class Say(
        val text: String,
    ) : StubTurn

    /** Calls [tool] with [args], all strings. */
    data class Call(
        val tool: String,
        val args: Map<String, String>,
    ) : StubTurn
}

/**
 * A model gateway on 127.0.0.1 that streams Chat Completions: a request is answered by the script
 * whose key its body holds (a piece of the task's prompt), with the turn after as many as the
 * conversation already has, made from the request's body. A request of no script, or past a
 * script's end, is answered 500.
 */
internal class StubGateway(
    private val scripts: Map<String, List<(String) -> StubTurn>>,
) : AutoCloseable {
    private val server = MockWebServer()

    /** Every request's key header and body, in order. */
    val requests: MutableList<Pair<String?, String>> = mutableListOf()

    init {
        server.dispatcher =
            object : Dispatcher() {
                @Synchronized
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body?.utf8().orEmpty()
                    requests += request.headers["Authorization"] to body
                    val script = scripts.entries.firstOrNull { it.key in body }?.value
                    val turn = script?.getOrNull(ASSISTANT.findAll(body).count())
                    return turn?.let { answer(it(body)) } ?: MockResponse(code = 500)
                }
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    /** The OpenAI path of the gateway. */
    val url: String get() = server.url("/v1").toString()

    /** The port it listens on. */
    val port: Int get() = server.port

    override fun close() = server.close()

    private fun answer(turn: StubTurn): MockResponse {
        val (delta, finish) =
            when (turn) {
                is StubTurn.Say -> buildJsonObject { put("content", turn.text) } to "stop"
                is StubTurn.Call -> callOf(turn) to "tool_calls"
            }
        val chunks = listOf(chunk(delta, null), chunk(buildJsonObject {}, finish), "[DONE]")
        return MockResponse
            .Builder()
            .addHeader("Content-Type", "text/event-stream")
            .body(chunks.joinToString("") { "data: $it\n\n" })
            .build()
    }

    private fun callOf(turn: StubTurn.Call) =
        buildJsonObject {
            put(
                "tool_calls",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("index", 0)
                            put("id", "call-${requests.size}")
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", turn.tool)
                                val args = buildJsonObject { for ((key, value) in turn.args) put(key, value) }
                                put("arguments", args.toString())
                            }
                        },
                    )
                },
            )
        }

    private fun chunk(
        delta: JsonObject,
        finish: String?,
    ): String =
        buildJsonObject {
            put("id", "c")
            put("object", "chat.completion.chunk")
            put("created", 1)
            put("model", "gpt-6-luna")
            put(
                "choices",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("index", 0)
                            put("delta", delta)
                            put("finish_reason", finish)
                        },
                    )
                },
            )
        }.toString()

    private companion object {
        val ASSISTANT = Regex("\"role\":\"assistant\"")
    }
}
