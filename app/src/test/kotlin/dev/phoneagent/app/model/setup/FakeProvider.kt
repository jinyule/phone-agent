package dev.phoneagent.app.model.setup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import java.util.concurrent.Semaphore
import kotlin.time.Duration.Companion.seconds

/**
 * An OpenAI-compatible Chat Completions server on loopback for "test and save": a model listing,
 * and a trial that calls the tool with the token it was asked for. [listingStatus] and
 * [trialStatus] make either step fail with the provider's own error body; [holdTrials] keeps the
 * trial calls waiting until released; [trialBody] answers the trial with a body of its own.
 * [retryAfter], when set, goes with every error as its `Retry-After`. A request with one of the
 * [refusedTokens] is answered with 401, whatever it asks.
 */
internal class FakeProvider : AutoCloseable {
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

    @Volatile var retryAfter: String? = null

    /** Whether every error quotes the request's Authorization header, as some providers do. */
    @Volatile var quoting: Boolean = false

    /** Tokens the server takes from nobody. */
    @Volatile var refusedTokens: Set<String> = emptySet()

    @Volatile var listing: String = """{"object":"list","data":[{"id":"main-model","context_length":32768}]}"""

    /**
     * When set, a trial's reply is streamed with its end held back until [close] ([HeldEnds]):
     * whoever closes the reply reads the socket for its end.
     */
    @Volatile var holdTrialEnds: Boolean = false

    private val heldEnds = HeldEnds()

    @Volatile private var hold: Hold? = null

    /** Trials wait from now on, each until [Hold.release] lets it answer. */
    fun holdTrials(): Hold = Hold().also { hold = it }

    /**
     * Held trials: each one that starts waiting is reported once to [nextTrial]; the first one
     * also completes [arrival].
     */
    class Hold {
        private val arrivals = Channel<String?>(Channel.UNLIMITED)
        private val passes = Semaphore(0)
        private val first = CompletableDeferred<Unit>()

        /** Completes when the first trial starts waiting. */
        val arrival: Deferred<Unit> get() = first

        /**
         * The next waiting trial's model, or null if [request] ends before that trial. Throws
         * `TimeoutCancellationException` when neither happens within [HANG], a limit that only ends
         * a run that hangs.
         */
        suspend fun nextTrial(request: Job): String? =
            withTimeout(HANG) {
                select {
                    arrivals.onReceive { it }
                    request.onJoin { null }
                }
            }

        /** Lets [count] trials answer, waiting ones first; by default every one from now on. */
        fun release(count: Int = ALL) = passes.release(count)

        internal fun await(model: String?) {
            check(arrivals.trySend(model).isSuccess)
            first.complete(Unit)
            passes.acquire()
        }

        private companion object {
            const val ALL = 1_000
            val HANG = 120.seconds
        }
    }

    /** Every request: method, path, Authorization header and model asked for. */
    val requests: MutableList<Seen> = CopyOnWriteArrayList()

    /** The body of each request that had one, in order. */
    val bodies: MutableList<String> = CopyOnWriteArrayList()

    data class Seen(
        val method: String,
        val path: String,
        val authorization: String?,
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
    val baseUrl: String get() = "http://$LOOPBACK:${server.port}/v1"

    private fun answer(request: RecordedRequest): MockResponse {
        val body = request.body?.utf8()
        val sent = body?.let { Json.parseToJsonElement(it).jsonObject }
        val seen =
            Seen(
                request.method,
                request.url.encodedPath,
                request.headers["Authorization"],
                sent?.get("model")?.jsonPrimitive?.content,
            )
        requests += seen
        body?.let(bodies::add)
        val quoted = if (quoting) ": ${seen.authorization}" else ""
        return when {
            seen.authorization?.removePrefix("Bearer ") in refusedTokens -> {
                error(UNAUTHORIZED, "The token was refused$quoted")
            }

            request.url.encodedPath.endsWith("/models") -> {
                if (listingStatus ==
                    200
                ) {
                    json(listing)
                } else {
                    error(listingStatus, "Invalid API key provided: ${request.headers["Authorization"]}")
                }
            }

            trialStatus != 200 -> {
                error(trialStatus, "The model does not exist$quoted")
            }

            else -> {
                hold?.await(seen.model)
                trial(sent!!, responses = request.url.encodedPath.endsWith("/responses"))
            }
        }
    }

    /**
     * The token in the trial prompt (`Call confirm_connection with token "pa-…".`): the last message's
     * content (Chat Completions) or the last part of the last input item (Responses).
     */
    private fun tokenOf(sent: JsonObject): String {
        val content = (sent["messages"] ?: sent["input"])!!.jsonArray.last().jsonObject["content"]!!
        val prompt =
            if (content is JsonArray) {
                content
                    .last()
                    .jsonObject["text"]!!
                    .jsonPrimitive.content
            } else {
                content.jsonPrimitive.content
            }
        return Regex("token \"([^\"]+)\"").find(prompt)!!.groupValues[1]
    }

    private fun trial(
        sent: JsonObject,
        responses: Boolean,
    ): MockResponse {
        trialStream?.let {
            return MockResponse
                .Builder()
                .setHeader(
                    "Content-Type",
                    "text/event-stream",
                ).body(it)
                .build()
        }
        val sse =
            trialBody ?: run {
                val args = buildJsonObject { put("token", tokenOf(sent)) }.toString()
                if (responses) responsesCall(args) else chatCall(args)
            }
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

    private fun chatCall(args: String): String {
        val chunks =
            listOf(
                """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_t","function":""" +
                    """{"name":"confirm_connection","arguments":${JsonPrimitive(args)}}}]}}]}""",
                """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        return chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
    }

    private fun responsesCall(args: String): String {
        val item =
            buildJsonObject {
                put("type", "function_call")
                put("call_id", "call_t")
                put("name", "confirm_connection")
                put("arguments", args)
            }
        val events =
            listOf(
                """{"type":"response.output_item.done","item":$item}""",
                """{"type":"response.completed","response":{"status":"completed"}}""",
            )
        return events.joinToString("") { "data: $it\n\n" }
    }

    private fun json(text: String) =
        MockResponse
            .Builder()
            .setHeader("Content-Type", "application/json")
            .body(text)
            .build()

    private fun error(
        status: Int,
        message: String,
    ) = MockResponse
        .Builder()
        .code(status)
        .setHeader("Content-Type", "application/json")
        .apply { retryAfter?.let { setHeader("Retry-After", it) } }
        .body("""{"error":{"message":"$message"}}""")
        .build()

    override fun close() {
        heldEnds.close()
        server.close()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val UNAUTHORIZED = 401
    }
}
