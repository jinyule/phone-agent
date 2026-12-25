package dev.phoneagent.app.signin

import dev.phoneagent.app.model.ModelAdapters
import dev.phoneagent.app.model.setup.ProviderChecks
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.testing.openAiAdaptersTo
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The models of a ChatGPT plan on loopback, standing in for OpenAI's API: it lists one model, calls
 * the tool of "test and save" as asked, and answers every other request with [REPLY]. [tokens] are
 * the bearer tokens of the requests, in order.
 */
internal class PlanModelServer : AutoCloseable {
    private val server = MockWebServer()
    val tokens: MutableList<String> = CopyOnWriteArrayList()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
            }
        server.start(InetAddress.getByName(LOOPBACK), 0)
    }

    private val origin = "http://$LOOPBACK:${server.port}"

    val checks: ProviderChecks = ProviderChecks(openAi = { openAiAdaptersTo(origin, it).probe() })

    fun adapters(credentials: CredentialResolver): ModelAdapters =
        ModelAdapters(openAiAdaptersTo(origin, credentials), AnthropicAdapters(credentials))

    private fun answer(request: RecordedRequest): MockResponse {
        tokens += request.headers["Authorization"].orEmpty().removePrefix("Bearer ")
        if (request.url.encodedPath.endsWith("/models")) return reply("application/json", CATALOG)
        val sent = request.body?.utf8().orEmpty()
        val item = if (TRIAL_TOOL in sent) call(sent) else message()
        val events =
            "data: {\"type\":\"response.output_item.done\",\"item\":$item}\n\n" +
                "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        return reply("text/event-stream", events)
    }

    /** The call the trial's prompt asks for, with the token it names. */
    private fun call(sent: String): JSONObject {
        val token = sent.substringAfter("token \\\"").substringBefore("\\\"")
        return JSONObject()
            .put("type", "function_call")
            .put("call_id", "call_t")
            .put("name", TRIAL_TOOL)
            .put("arguments", JSONObject().put("token", token).toString())
    }

    private fun message() =
        JSONObject(
            """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$REPLY"}]}""",
        )

    private fun reply(
        type: String,
        body: String,
    ) = MockResponse
        .Builder()
        .setHeader("Content-Type", type)
        .body(body)
        .build()

    override fun close() = server.close()

    companion object {
        /** What a task is answered. */
        const val REPLY = "Hello from the plan"

        /** The name of the one model. */
        const val MODEL = "Test Plan"

        private const val LOOPBACK = "127.0.0.1"
        private const val TRIAL_TOOL = "confirm_connection"
        private const val CATALOG =
            """{"models":[{"slug":"test-plan-model","display_name":"$MODEL","visibility":"list",""" +
                """"architecture":{"input_modalities":["text","image"]}}]}"""
    }
}
