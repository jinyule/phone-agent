package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.anthropic.Kit.assertKey
import dev.phoneagent.core.model.anthropic.Kit.base
import dev.phoneagent.core.model.anthropic.Kit.enqueueError
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import dev.phoneagent.core.model.anthropic.Kit.json
import dev.phoneagent.core.model.anthropic.Kit.next
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

/** [AnthropicProbe]: the listing, the trial call, and what their results may show. */
class AnthropicProbeTest {
    private val server = Kit.loopbackServer()
    private val gateway get() = Kit.profile(server.base())
    private val candidate = ModelId("gateway-model")
    private val capabilities = ModelCapabilities(tools = false, vision = false, contextTokens = 128_000)

    @AfterEach
    fun closeServer() = server.close()

    private fun probe(
        credentials: CredentialResolver = Keys(),
        client: OkHttpClient = AnthropicTimeouts().client(),
        limits: AnthropicReplyLimits = AnthropicReplyLimits(),
    ): AnthropicProbe = Kit.adapters(credentials, client, limits).probe()

    /** A client that sends every request to [server] whatever its address (for the Claude API's own profile). */
    private fun rerouting(): OkHttpClient {
        val target = server.base().toHttpUrl()
        return AnthropicTimeouts()
            .client()
            .newBuilder()
            .addInterceptor { chain ->
                val url =
                    chain
                        .request()
                        .url
                        .newBuilder()
                        .scheme(target.scheme)
                        .host(target.host)
                        .port(target.port)
                        .build()
                chain.proceed(
                    chain
                        .request()
                        .newBuilder()
                        .url(url)
                        .build(),
                )
            }.build()
    }

    private fun listing(
        vararg entries: String,
        more: Boolean = false,
    ) = MockResponse
        .Builder()
        .addHeader("Content-Type", "application/json")
        .body("""{"data":[${entries.joinToString(",")}],"has_more":$more,"first_id":null,"last_id":null}""")
        .build()

    private fun noListing() = server.enqueueError(404, """{"type":"error","error":{"type":"not_found_error"}}""")

    private suspend fun AnthropicProbe.run(
        profile: ProviderProfile = gateway,
        model: ModelId = candidate,
        capabilities: ModelCapabilities = this@AnthropicProbeTest.capabilities,
        settings: AnthropicSettings = AnthropicSettings.defaultsFor(profile, model),
    ): AnthropicProbeResult = testAndSave(profile, model, capabilities, token = TOKEN, settings = settings)

    @Test
    fun `the listing asks for the largest page with the API version, the key and the profile's headers`() =
        runTest {
            noListing()
            server.enqueueSse(trial())
            val profile = Kit.profile(server.base(), headers = mapOf("X-Team" to "phone"))
            probe().run(profile)
            val sent = server.next()
            assertEquals("GET", sent.method)
            assertEquals("/v1/models", sent.url.encodedPath)
            assertEquals("1000", sent.url.queryParameter("limit"))
            assertEquals(AnthropicWire.API_VERSION, sent.headers["anthropic-version"])
            assertEquals("application/json", sent.headers["Accept"])
            assertEquals("phone", sent.headers["X-Team"])
            assertNull(sent.headers["anthropic-beta"])
            sent.assertKey(Kit.FAKE_KEY)

            noListing()
            server.enqueueSse(trial())
            val bearer = AnthropicSettings(auth = AnthropicAuth.BEARER, apiVersion = "2026-01-01")
            probe().run(settings = bearer)
            server.next()
            val withBearer = server.next()
            assertEquals("2026-01-01", withBearer.headers["anthropic-version"])
            withBearer.assertKey(Kit.FAKE_KEY, bearer = true)
        }

    @Test
    fun `listing entries give their window and whether they see images`() =
        runTest {
            server.enqueue(
                listing(
                    """{"id":"gateway-model","display_name":"G","max_input_tokens":200000,""" +
                        """"capabilities":{"image_input":{"supported":true}}}""",
                    """{"id":"no-window","max_input_tokens":null}""",
                    """{"id":"zero-window","max_input_tokens":0,"capabilities":{"image_input":{"supported":false}}}""",
                    """{"id":"gateway-model"}""",
                    """{"id":""}""",
                    """{"id":"${"x".repeat(300)}"}""",
                    """{"display_name":"no id"}""",
                    """"not an object"""",
                ),
            )
            server.enqueueSse(trial())
            val passed = probe().run() as AnthropicProbeResult.Passed
            assertEquals(
                listOf(
                    AnthropicListedModel(candidate, 200_000, vision = true),
                    AnthropicListedModel(ModelId("no-window")),
                    AnthropicListedModel(ModelId("zero-window"), vision = false),
                ),
                passed.models,
            )
            assertEquals(true, passed.candidateListed)
        }

    @Test
    fun `an endpoint without a listing is tested by the trial alone`() =
        runTest {
            for (status in listOf(404, 405, 501)) {
                server.enqueueError(status, "{}")
                server.enqueueSse(trial())
                val passed = probe().run() as AnthropicProbeResult.Passed
                assertNull(passed.models, "$status")
                assertNull(passed.candidateListed, "$status")
            }
            assertEquals(6, server.requestCount)
        }

    @Test
    fun `a refused listing fails the run with the provider's words, the key masked, and no trial`() =
        runTest {
            server.enqueueError(
                401,
                """{"type":"error","error":{"type":"authentication_error","message":"bad key ${Kit.FAKE_KEY}"}}""",
            )
            val failed = probe().run() as AnthropicProbeResult.Failed
            assertEquals(AnthropicProbeStep.LIST_MODELS, failed.step)
            assertEquals(ModelErrorKind.AUTH, failed.kind)
            assertTrue("bad key ${Redactor.MASK}" in failed.message, failed.message)
            assertFalse(Kit.FAKE_KEY in failed.message)
            assertNull(failed.reason)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `a refused listing shows no part of the key, behind an escape, a further escape or the cut`() =
        runTest {
            val key = "first-key-0123456789"
            val escaped = "${BS}u0066${key.drop(1)}"
            val refusals =
                mapOf(
                    "plain text, escaped" to (TEXT to "denied $escaped"),
                    "JSON, escaped once more" to (JSON to refusal("bad ${escaped.replace(BS, BS + BS)}")),
                    "JSON, cut inside the key" to (JSON to refusal("x".repeat(CUT_BEFORE_KEY) + key + " tail")),
                )
            // Collected first, so every refusal that shows the key is reported.
            val shown =
                refusals.mapValues { (_, refusal) ->
                    val (type, body) = refusal
                    server.enqueue(
                        MockResponse
                            .Builder()
                            .code(401)
                            .setHeader("Content-Type", type)
                            .body(body)
                            .build(),
                    )
                    val failed = probe(Keys(key)).run() as AnthropicProbeResult.Failed
                    listOf(failed.step, failed.kind, partsOf(key).filter { it in failed.message })
                }
            val masked = listOf(AnthropicProbeStep.LIST_MODELS, ModelErrorKind.AUTH, emptyList<String>())
            assertEquals(refusals.mapValues { masked }, shown)
            assertEquals(refusals.size, server.requestCount, "no trial")
        }

    @Test
    fun `a listing that is not JSON, has no data or is cut fails without quoting it`() =
        runTest {
            fun body(text: String) = MockResponse.Builder().body(text).build()
            val padding = "y".repeat(LISTING_LIMIT)
            val bodies =
                listOf(
                    "{<html> secret-ish words" to "is not JSON",
                    """{"models":[]}""" to "has no data array",
                    """["data"]""" to "has no data array",
                    """{"data":[{"id":"gateway-model"}],"pad":"$padding"}""" to "is not JSON, or longer than",
                )
            for ((text, says) in bodies) {
                server.enqueue(body(text))
                val failed = probe().run() as AnthropicProbeResult.Failed
                assertEquals(AnthropicProbeStep.LIST_MODELS, failed.step)
                assertEquals(ModelErrorKind.BAD_RESPONSE, failed.kind)
                assertTrue(says in failed.message, failed.message)
                assertFalse("secret-ish" in failed.message || "yyyy" in failed.message, "the body is not quoted")
            }
            assertEquals(bodies.size, server.requestCount)
        }

    @Test
    fun `an entry whose id holds the key is left out of the listing`() =
        runTest {
            val escaped = "model-\\u0073" + Kit.FAKE_KEY.drop(1)
            server.enqueue(
                listing(
                    """{"id":"model-${Kit.FAKE_KEY}","max_input_tokens":1000}""",
                    """{"id":"$escaped"}""",
                    """{"id":"model-shaped-sk-ant-api03-${"a".repeat(40)}"}""",
                    """{"id":"plain"}""",
                ),
            )
            server.enqueueSse(trial())
            val passed = probe().run() as AnthropicProbeResult.Passed
            assertEquals(listOf(AnthropicListedModel(ModelId("plain"))), passed.models)
            assertEquals(false, passed.candidateListed)
        }

    @Test
    fun `a candidate whose name holds the key, in full or in part, fails the run before any request`() =
        runTest {
            val names = listOf(Kit.FAKE_KEY, "model-${Kit.FAKE_KEY}", "${Kit.FAKE_KEY}-latest")
            val failed =
                names.associateWith { name ->
                    val result = probe().run(model = ModelId(name)) as? AnthropicProbeResult.Failed
                    listOf(result?.reason, result?.step, result?.message?.contains(Kit.FAKE_KEY))
                }
            val inTrial = listOf(AnthropicProbeFailure.CREDENTIAL_IN_TRIAL, AnthropicProbeStep.TOOL_CALL, false)
            assertEquals(names.associateWith { inTrial }, failed)
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `a candidate missing from a page with more is not known to be missing`() =
        runTest {
            suspend fun listed(
                more: Boolean,
                vararg ids: String,
            ): Boolean? {
                server.enqueue(listing(*ids.map { """{"id":"$it"}""" }.toTypedArray(), more = more))
                server.enqueueSse(trial())
                return (probe().run() as AnthropicProbeResult.Passed).candidateListed
            }
            assertNull(listed(true, "other"))
            assertEquals(true, listed(true, "other", candidate.value))
            assertEquals(false, listed(false, "other"))
        }

    @Test
    fun `a trial call with the token passes with the settings it was sent with`() =
        runTest {
            noListing()
            server.enqueueSse(trial())
            val settings = AnthropicSettings(eagerInputStreaming = false)
            val passed = probe().run(settings = settings) as AnthropicProbeResult.Passed
            assertEquals(settings, passed.settings)
            assertTrue(passed.capabilities.tools)
            assertEquals(setOf(VerifiedCapability.TOOL_CALL), passed.capabilities.verified)
            assertEquals(capabilities.contextTokens, passed.capabilities.contextTokens)
            server.next()
            val sent = server.next()
            assertEquals("/v1/messages", sent.url.encodedPath)
            val body = sent.json()
            assertEquals(JsonPrimitive(candidate.value), body["model"])
            val tool = (body["tools"] as JsonArray).single() as JsonObject
            assertEquals(JsonPrimitive("confirm_connection"), tool["name"])
            assertFalse("eager_input_streaming" in tool, "the given settings are sent")
            assertTrue(TOKEN in body["messages"].toString())
            sent.assertKey(Kit.FAKE_KEY)
        }

    @Test
    fun `replies other than the trial call fail without quoting the reply`() =
        runTest {
            val cut = AnthropicTrialProblem.NotFinished(StopReason.MAX_TOKENS)
            val wrong = AnthropicTrialProblem.WrongArguments
            val replies =
                listOf(
                    Triple(
                        textReply("I will not call it"),
                        "answered without calling the trial tool, with 18 characters",
                        AnthropicTrialProblem.NoToolCall(18),
                    ),
                    Triple(
                        trial("""{"token":"pa-other"}"""),
                        "an object whose token is a string of 8 characters",
                        wrong,
                    ),
                    Triple(trial("""{"token":7}"""), "an object whose token is a number", wrong),
                    Triple(trial("""{"other":"$TOKEN"}"""), "an object without a token", wrong),
                    Triple(trial("""["$TOKEN"]"""), "an array", wrong),
                    Triple(trial("{not json"), "not JSON (9 characters)", wrong),
                    Triple(trial(reason = "max_tokens"), "did not finish normally (stop reason MAX_TOKENS)", cut),
                    Triple(
                        textReply("cut", reason = "max_tokens"),
                        "did not finish normally (stop reason MAX_TOKENS)",
                        cut,
                    ),
                )
            val problems =
                replies.map { (reply, says) ->
                    noListing()
                    server.enqueueSse(reply)
                    val failed = probe().run() as AnthropicProbeResult.Failed
                    assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
                    assertNull(failed.kind)
                    assertNull(failed.reason)
                    assertTrue(says in failed.message, failed.message)
                    assertFalse("pa-other" in failed.message || "not json" in failed.message, failed.message)
                    failed.trial
                }
            assertEquals(replies.map { it.third }, problems)
        }

    @Test
    fun `a key in the trial request's own text fails the run before any request`() =
        runTest {
            for (key in listOf("confirm_connection", TOKEN, "connection check", "\"token\"")) {
                val failed = probe(Keys(key)).run() as AnthropicProbeResult.Failed
                assertEquals(AnthropicProbeFailure.CREDENTIAL_IN_TRIAL, failed.reason)
                assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
                assertNull(failed.kind)
            }
            assertEquals(0, server.requestCount)
            noListing()
            server.enqueueSse(trial())
            assertTrue(probe(Keys("unrelated-key-1")).run() is AnthropicProbeResult.Passed)
        }

    @Test
    fun `a reply that echoes the key fails with the fixed text`() =
        runTest {
            noListing()
            server.enqueueSse(textReply("here: ${Kit.FAKE_KEY}"))
            val failed = probe().run() as AnthropicProbeResult.Failed
            assertEquals(AnthropicProbeFailure.CREDENTIAL_ECHOED, failed.reason)
            assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
            assertEquals(ModelErrorKind.BAD_RESPONSE, failed.kind)
            assertEquals(
                "bad response: the reply contained a credential this request sent and was discarded",
                failed.message,
            )
            assertNull(failed.pastLimit, "no limit")
        }

    @Test
    fun `a trial reply with a line past the line limit is a bad response that names the limit, not an echoed key`() =
        runTest {
            // A key the trial request does not contain, but the fixed text of the failure does.
            noListing()
            server.enqueueSse("data: " + "x".repeat(LIMIT) + "\n\n")
            val limits = AnthropicReplyLimits(LIMIT.toLong(), 2L * LIMIT)
            val failed = probe(Keys("longer"), limits = limits).run() as AnthropicProbeResult.Failed
            assertNull(failed.reason, "no reason")
            assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
            assertEquals(ModelErrorKind.BAD_RESPONSE, failed.kind)
            assertEquals("bad response: a line of the reply is longer than $LIMIT bytes", failed.message)
            assertEquals(AnthropicPastLimit(AnthropicReplyLimit.LINE, LIMIT.toLong()), failed.pastLimit)
        }

    @Test
    fun `a trial reply past the reply limit is a bad response that names the limit, not an echoed key`() =
        runTest {
            noListing()
            // Short lines only, twice the line limit and more.
            server.enqueueSse(PING.repeat(2 * LIMIT / PING.length + 1))
            val limits = AnthropicReplyLimits(LIMIT.toLong(), 2L * LIMIT)
            val failed = probe(Keys("longer"), limits = limits).run() as AnthropicProbeResult.Failed
            assertNull(failed.reason, "no reason")
            assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
            assertEquals(ModelErrorKind.BAD_RESPONSE, failed.kind)
            assertEquals("bad response: the reply is longer than ${2L * LIMIT} bytes", failed.message)
            assertEquals(AnthropicPastLimit(AnthropicReplyLimit.REPLY, 2L * LIMIT), failed.pastLimit)
        }

    @Test
    fun `the Claude API's trial sends compaction, drop_block and the fallback with their betas`() =
        runTest {
            val official = Kit.profile()
            val main = AnthropicPresets.MAIN_MODEL
            val known = checkNotNull(AnthropicPresets.capabilities(main))
            noListing()
            server.enqueueSse(trial())
            val passed = probe(client = rerouting()).run(official, main, known) as AnthropicProbeResult.Passed
            assertEquals(AnthropicSettings.defaultsFor(official, main), passed.settings)
            assertNull(server.next().headers["anthropic-beta"], "the listing sends no beta")
            val sent = server.next()
            assertEquals(
                listOf(
                    "server-side-fallback-2026-07-01",
                    "thinking-binding-controls-2026-08-01",
                    "compact-2026-01-12",
                ),
                sent.headers["anthropic-beta"]?.split(","),
            )
            val body = sent.json()
            assertTrue("context_management" in body, "compaction")
            assertTrue("fallbacks" in body)
            assertTrue("block_binding" in body["thinking"].toString())

            noListing()
            server.enqueueSse(trial())
            probe().run(model = main, capabilities = known)
            server.next()
            val onGateway = server.next()
            assertNull(onGateway.headers["anthropic-beta"])
            assertFalse("context_management" in onGateway.json() || "fallbacks" in onGateway.json())
        }

    @Test
    fun `a listed window below the caller's floor fails at the listing and sends no trial`() =
        runTest {
            fun withWindow(entry: String) = listing("""{"id":"gateway-model"$entry}""")

            suspend fun floored(floor: Long? = FLOOR) =
                probe().testAndSave(gateway, candidate, capabilities, token = TOKEN, contextFloor = floor)
            // At the floor, with no floor, not on the page, without a window, without a listing: the trial runs.
            val passing =
                listOf(
                    { server.enqueue(withWindow(""","max_input_tokens":150000""")) } to FLOOR,
                    { server.enqueue(withWindow(""","max_input_tokens":1""")) } to null,
                    { server.enqueue(listing("""{"id":"other","max_input_tokens":1}""")) } to FLOOR,
                    { server.enqueue(withWindow("")) } to FLOOR,
                    { noListing() } to FLOOR,
                )
            val results =
                passing.map { (listed, floor) ->
                    listed()
                    server.enqueueSse(trial())
                    floored(floor).javaClass.simpleName
                }
            assertEquals(passing.map { "Passed" }, results)
            assertEquals(2 * passing.size, server.requestCount)
            // Below the floor: a trial that would pass is queued, and is not sent.
            server.enqueue(withWindow(""","max_input_tokens":149999"""))
            server.enqueueSse(trial())
            assertEquals(
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.LIST_MODELS,
                    null,
                    "the listing gives gateway-model a context window of 149999; it needs at least 150000",
                    window = AnthropicWindowBelowFloor(candidate, 149_999, FLOOR),
                ),
                floored(),
            )
            assertEquals(1 + 2 * passing.size, server.requestCount, "only the listing")
        }

    @Test
    fun `settings the window cannot take fail the trial before it is sent`() =
        runTest {
            val official = Kit.profile()
            val main = AnthropicPresets.MAIN_MODEL
            val small = checkNotNull(AnthropicPresets.capabilities(main)).copy(contextTokens = 150_000)
            noListing()
            val failed = probe(client = rerouting()).run(official, main, small) as AnthropicProbeResult.Failed
            assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
            assertEquals(ModelErrorKind.INVALID_REQUEST, failed.kind)
            assertTrue("150000" in failed.message, failed.message)
            assertEquals(1, server.requestCount, "only the listing")
        }

    @Test
    fun `every key the run sent is masked, including one handed out after the listing`() =
        runTest {
            val first = "first-key-0123456789"
            val second = "second-key-0123456789"
            server.enqueue(listing("""{"id":"model-$second"}""", """{"id":"plain"}"""))
            server.enqueueSse(trial())
            val passed = probe(Keys(first, second)).run() as AnthropicProbeResult.Passed
            assertEquals(listOf(AnthropicListedModel(ModelId("plain"))), passed.models)
            server.next().assertKey(first)
            server.next().assertKey(second)

            noListing()
            server.enqueueError(
                400,
                """{"type":"error","error":{"type":"invalid_request_error","message":"no: $first and $second"}}""",
            )
            val failed = probe(Keys(first, second)).run() as AnthropicProbeResult.Failed
            assertEquals(ModelErrorKind.INVALID_REQUEST, failed.kind)
            assertEquals(AnthropicProbeStep.TOOL_CALL, failed.step)
            assertTrue("no: ${Redactor.MASK} and ${Redactor.MASK}" in failed.message, failed.message)
        }

    @Test
    fun `a key HTTP cannot carry fails the listing step without a request`() =
        runTest {
            val failed = probe(Keys("bad\nkey-0123456789")).run() as AnthropicProbeResult.Failed
            assertEquals(AnthropicProbeStep.LIST_MODELS, failed.step)
            assertEquals(ModelErrorKind.AUTH, failed.kind)
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `no key sends no key, and a profile of another protocol is refused before any request`() =
        runTest {
            noListing()
            server.enqueueSse(trial())
            val keyless = Kit.profile(server.base(), credential = Credential.None)
            assertTrue(probe(Keys(null)).run(keyless) is AnthropicProbeResult.Passed)
            server.next().assertKey(null)
            server.next().assertKey(null)
            val chat = gateway.copy(protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS)
            assertThrows<IllegalArgumentException> { probe().run(chat) }
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `the trial request reads no images`() =
        runTest {
            assertThrows<IOException> { NO_IMAGES.bytes(Kit.blob('f')) }
        }

    @Test
    fun `the recording resolver hands out what it gets and keeps each secret as sent`() =
        runTest {
            val keys = Keys("  spaced-key  ", null, "")
            val recording = RecordingCredentials(keys)
            assertEquals(SecretValue("  spaced-key  "), recording.secret(Kit.KEY, rejected = null))
            assertNull(recording.secret(Kit.KEY, rejected = SecretValue("spaced-key")))
            assertEquals(SecretValue(""), recording.secret(Kit.KEY, rejected = null))
            assertEquals(listOf("spaced-key"), recording.known())
            assertEquals(listOf(null, SecretValue("spaced-key"), null), keys.asked.map { it.second })
        }

    @Test
    fun `the recording resolver passes a refused value on as it is`() =
        runTest {
            val refused = mutableListOf<Pair<Credential, SecretValue>>()
            val inner =
                object : CredentialResolver {
                    override suspend fun secret(
                        credential: Credential,
                        rejected: SecretValue?,
                    ): SecretValue? = null

                    override suspend fun refused(
                        credential: Credential,
                        value: SecretValue,
                    ) {
                        refused += credential to value
                    }
                }
            RecordingCredentials(inner).refused(Kit.KEY, SecretValue(" sent "))
            assertEquals(listOf(Kit.KEY to SecretValue(" sent ")), refused)
        }

    /** An Anthropic error body whose message is [message]. */
    private fun refusal(message: String) =
        """{"type":"error","error":{"type":"authentication_error","message":"$message"}}"""

    /** Every run of [KEY_PART] characters of [key]. */
    private fun partsOf(key: String): List<String> = key.windowed(KEY_PART)

    private companion object {
        const val TOKEN = "pa-1234"
        const val FLOOR = 150_000L
        const val TEXT = "text/plain"
        const val JSON = "application/json"
        const val KEY_PART = 6

        /** Characters of the error message before the key: the detail cut falls inside it. */
        const val CUT_BEFORE_KEY = 490
        val BS = 92.toChar().toString()
        const val LISTING_LIMIT = 8 * 1024 * 1024

        /** The smallest line limit of [AnthropicReplyLimits]. */
        const val LIMIT = 64 * 1024
        const val PING = ": ping\n"

        val MESSAGE_START =
            "message_start" to
                """{"type":"message_start","message":{"id":"msg_1","model":"gateway-model","content":[]}}"""
        val MESSAGE_STOP = "message_stop" to """{"type":"message_stop"}"""

        fun end(reason: String) =
            "message_delta" to
                """{"type":"message_delta","delta":{"stop_reason":"$reason"},""" +
                """"usage":{"output_tokens":1}}"""

        /** A reply calling the trial tool with [args]. */
        fun trial(
            args: String = """{"token":"$TOKEN"}""",
            reason: String = "tool_use",
        ): String =
            Kit.sse(
                MESSAGE_START,
                "content_block_start" to
                    """{"type":"content_block_start","index":0,""" +
                    """"content_block":{"type":"tool_use","id":"toolu_1","name":"confirm_connection","input":{}}}""",
                "content_block_delta" to
                    """{"type":"content_block_delta","index":0,""" +
                    """"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(args)}}}""",
                "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                end(reason),
                MESSAGE_STOP,
            )

        /** A reply with [text] only. */
        fun textReply(
            text: String,
            reason: String = "end_turn",
        ): String =
            Kit.sse(
                MESSAGE_START,
                "content_block_start" to
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                "content_block_delta" to
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""",
                "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                end(reason),
                MESSAGE_STOP,
            )
    }
}
