package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.openai.Kit.assertBearer
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.next
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The model list of ChatGPT plan sign-in (Sign in with ChatGPT, "Models and inference", checked
 * 2026-11-21): a `models` array of `slug`, `display_name` and `visibility`, where only `"list"`
 * entries are meant for a picker, read with the plan's token and its error rules. Read strictly
 * (model-layer §4.2): nothing but that array, those slugs and that exact string, and no model outside
 * the shown entries is tried.
 */
class PlanListingTest {
    @StartStop
    private val server = Kit.server()

    private fun profile(credential: Credential = Kit.PLAN) =
        Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = credential)

    private fun adapters(keys: Keys = Keys()) = Kit.adapters(keys, planBase = server.base())

    /** A catalog entry; [visibility] `null` leaves the field out. */
    private fun entry(
        slug: String,
        displayName: String? = null,
        visibility: JsonElement? = null,
    ): JsonObject =
        buildJsonObject {
            put("slug", slug)
            displayName?.let { put("display_name", it) }
            visibility?.let { put("visibility", it) }
        }

    private fun catalog(vararg entries: JsonObject): String =
        buildJsonObject { put("models", JsonArray(entries.toList())) }.toString()

    private fun enqueueListing(body: String) {
        server.enqueue(MockResponse.Builder().body(body).build())
    }

    private val mixed =
        catalog(
            entry("gpt-a", "GPT A", LIST),
            entry("gpt-hidden", "Hidden", JsonPrimitive("hide")),
            entry("gpt-b", visibility = LIST),
            entry("gpt-c", "GPT C"),
            entry("gpt-null", "Null", JsonNull),
            entry("gpt-number", "Number", JsonPrimitive(1)),
            entry("gpt-capital", "Capital", JsonPrimitive("List")),
            entry("gpt-array", "Array", JsonArray(listOf(LIST))),
        )

    @Test
    fun `the plan catalog shows only entries whose visibility is the string list, in order, by name`() =
        runTest {
            enqueueListing(mixed)
            assertEquals(
                listOf(
                    ListedModel(ModelId("gpt-a"), displayName = "GPT A"),
                    ListedModel(ModelId("gpt-b")),
                ),
                adapters().probe().listModels(profile()),
            )
            val sent = server.next()
            assertEquals("/v1/models", sent.url.encodedPath)
            sent.assertBearer(Kit.FAKE_KEY)
        }

    @Test
    fun `other listings ignore visibility but keep display names`() =
        runTest {
            enqueueListing(mixed)
            val models = adapters().probe().listModels(profile(Kit.KEY))!!
            assertEquals(
                listOf("gpt-a", "gpt-hidden", "gpt-b", "gpt-c", "gpt-null", "gpt-number", "gpt-capital", "gpt-array"),
                models.map { it.id.value },
            )
            assertEquals(
                listOf("GPT A", "Hidden", null, "GPT C", "Null", "Number", "Capital", "Array"),
                models.map { it.displayName },
            )
        }

    @Test
    fun `a plan catalog entry is known by its slug only`() =
        runTest {
            enqueueListing(
                """{"models":[""" +
                    """{"id":"by-id","visibility":"list"},""" +
                    """{"id":"id-of-b","slug":"by-slug","visibility":"list"},""" +
                    """{"slug":7,"visibility":"list"}""" +
                    "]}",
            )
            assertEquals(listOf(ListedModel(ModelId("by-slug"))), adapters().probe().listModels(profile()))

            // An API key's listing still takes an id first.
            enqueueListing("""{"data":[{"id":"id-of-b","slug":"by-slug"},{"slug":"slug-only"}]}""")
            assertEquals(
                listOf(ListedModel(ModelId("id-of-b")), ListedModel(ModelId("slug-only"))),
                adapters().probe().listModels(profile(Kit.KEY)),
            )
        }

    @Test
    fun `a plan catalog is the models array only`() =
        runTest {
            enqueueListing("""{"data":[{"slug":"gpt-a","visibility":"list"}]}""")
            val error = assertThrows<ModelError.BadResponse> { adapters().probe().listModels(profile()) }
            assertEquals("bad response: model list has no models array", error.message)

            enqueueListing("""{"data":[],"models":[{"slug":"gpt-a","visibility":"list"}]}""")
            assertEquals(listOf(ListedModel(ModelId("gpt-a"))), adapters().probe().listModels(profile()))
        }

    @Test
    fun `a plan catalog that is not found is an error, not a provider without a listing`() =
        runTest {
            for (status in listOf(404, 405, 501)) {
                server.enqueueError(status, "{}")
                assertThrows<ModelError> { adapters().probe().listModels(profile()) }
                server.enqueueError(status, "{}")
                assertEquals(null, adapters().probe().listModels(profile(Kit.KEY)), "API key, $status")
            }
            assertEquals(6, server.requestCount)
        }

    @Test
    fun `test and save refuses a model the plan catalog does not show, before the trial`() =
        runTest {
            val withId = mixed.removeSuffix("]}") + """,{"id":"by-id","visibility":"list"}]}"""
            for (candidate in listOf("gpt-hidden", "gpt-c", "gpt-null", "gpt-capital", "not-there", "by-id")) {
                enqueueListing(withId)
                val keys = Keys()
                val result = adapters(keys).probe().testAndSave(profile(), ModelId(candidate), Kit.capabilities())
                assertEquals(
                    ProbeResult.Failed(
                        ProbeStep.TOOL_CALL,
                        null,
                        "the signed-in ChatGPT account's model list does not show this model; pick one it shows",
                        ProbeFailureReason.NOT_IN_CATALOG,
                    ),
                    result,
                    candidate,
                )
                assertEquals(listOf(Kit.PLAN to null), keys.asked, candidate)
                assertEquals("/v1/models", server.next().url.encodedPath, candidate)
            }
            assertEquals(6, server.requestCount, "a trial request was sent")
        }

    @Test
    fun `an API key's test and save tries a model its listing lacks`() =
        runTest {
            enqueueListing("""{"data":[{"id":"gpt-a"}]}""")
            server.enqueueSse(TRIAL_REPLY)
            val passed =
                adapters()
                    .probe()
                    .testAndSave(profile(Kit.KEY), ModelId("gpt-b"), Kit.capabilities(), token = "pa-1")
                    as ProbeResult.Passed
            assertEquals(false, passed.candidateListed)
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `display names a picker cannot show as they are are left out, their models kept`() =
        runTest {
            val names =
                listOf(
                    "  Spaced  " to "Spaced",
                    "" to null,
                    "   " to null,
                    "n".repeat(256) to "n".repeat(256),
                    "n".repeat(257) to null,
                    "Bell" + Char(7) to null,
                    "Right" + Char(0x202E) + "to left" to null,
                    "Shown with ${Kit.FAKE_KEY}" to null,
                )
            enqueueListing(catalog(*names.mapIndexed { i, (name, _) -> entry("m$i", name, LIST) }.toTypedArray()))
            val models = adapters().probe().listModels(profile())!!
            assertEquals(names.indices.map { "m$it" }, models.map { it.id.value })
            val mismatches =
                names.zip(models).mapNotNull { (pair, model) ->
                    val (name, expected) = pair
                    "${model.id.value} (${name.length} chars): ${model.displayName?.length}".takeIf {
                        model.displayName != expected
                    }
                }
            assertEquals(emptyList<String>(), mismatches)
        }

    @Test
    fun `a 401 gets one fresh token, a second one is reported as it classifies`() =
        runTest {
            server.enqueueError(401, """{"error":{"message":"token expired"}}""")
            enqueueListing(catalog(entry("gpt-a", visibility = LIST)))
            val keys = Keys("plan-token-old", "plan-token-new")
            assertEquals(listOf(ListedModel(ModelId("gpt-a"))), adapters(keys).probe().listModels(profile()))
            assertEquals(listOf(Kit.PLAN to null, Kit.PLAN to SecretValue("plan-token-old")), keys.asked)
            server.next().assertBearer("plan-token-old")
            server.next().assertBearer("plan-token-new")

            server.enqueueError(401, "{}")
            server.enqueueError(401, """{"detail":"not accepted"}""", "x-request-id" to "req_list_2")
            val twice = Keys("plan-token-one", "plan-token-two")
            val second = assertThrows<ModelError.Auth> { adapters(twice).probe().listModels(profile()) }
            assertEquals(ErrorDiagnostic(401, BodyShape.DETAIL, requestId = "req_list_2"), second.diagnostic)
            assertEquals(4, server.requestCount)

            // A grant that does not authorize the request: a fresh token would not change it.
            server.enqueueError(401, """{"error":{"code":"chatpass_v2_scope_not_authorized"}}""")
            val grant = Keys("plan-token-one", "plan-token-two")
            assertThrows<ModelError.Auth> { adapters(grant).probe().listModels(profile()) }
            assertEquals(listOf(Kit.PLAN to null), grant.asked)
            assertEquals(5, server.requestCount)
        }

    @Test
    fun `after a refresh the listing masks the rejected token and the new one`() =
        runTest {
            server.enqueueError(401, "{}")
            enqueueListing(
                catalog(
                    entry("gpt-a", "Holds plan-token-new", LIST),
                    entry("plan-token-new", visibility = LIST),
                    entry("plan-token-old", visibility = LIST),
                    entry("gpt-b", "Holds plan-token-old", LIST),
                ),
            )
            val models = adapters(Keys("plan-token-old", "plan-token-new")).probe().listModels(profile())!!
            assertEquals(listOf(ListedModel(ModelId("gpt-a")), ListedModel(ModelId("gpt-b"))), models)
        }

    @Test
    fun `an API key's 401 is not refreshed`() =
        runTest {
            server.enqueueError(401, """{"error":{"message":"Incorrect API key"}}""")
            val keys = Keys()
            assertThrows<ModelError.Auth> { adapters(keys).probe().listModels(profile(Kit.KEY)) }
            assertEquals(1, keys.asked.size)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `plan listing failures map as plan errors, with a diagnostic`() =
        runTest {
            server.enqueueError(403, """{"detail":"Not in this region."}""", "x-request-id" to "req_list_1")
            val error = assertThrows<ModelError.PlanNotEligible> { adapters().probe().listModels(profile()) }
            assertEquals("plan not eligible: ${PlanErrors.WORDS_LEFT_OUT}", error.message)
            assertEquals(ErrorDiagnostic(403, BodyShape.DETAIL, requestId = "req_list_1"), error.diagnostic)
            server.enqueueError(403, """{"detail":"Not in this region."}""", "x-request-id" to "req_list_2")
            val keyed = assertThrows<ModelError.Auth> { adapters().probe().listModels(profile(Kit.KEY)) }
            assertEquals(null, keyed.diagnostic)
        }

    @Test
    fun `test and save keeps a plan failure's diagnostic, masked with every secret the run sent`() =
        runTest {
            // The listing's request id is the trial's token: the run sent it, so it is left out.
            enqueueListing(catalog(entry("gpt-a", visibility = LIST)))
            server.enqueueError(
                429,
                """{"error":{"code":"plan-token-two","message":"slow down"}}""",
                "x-request-id" to "plan-token-one",
            )
            val keys = Keys("plan-token-one", "plan-token-two")
            val failed =
                adapters(
                    keys,
                ).probe().testAndSave(profile(), ModelId("gpt-a"), Kit.capabilities()) as ProbeResult.Failed
            assertEquals(ProbeStep.TOOL_CALL, failed.step)
            assertEquals(ErrorDiagnostic(429, BodyShape.ERROR_OBJECT), failed.diagnostic)

            server.enqueueError(403, """{"error":{"code":"usage_not_included"}}""", "x-request-id" to "req_l")
            val listing = adapters().probe().testAndSave(profile(), ModelId("gpt-a"), Kit.capabilities())
            assertEquals(
                ErrorDiagnostic(403, BodyShape.ERROR_OBJECT, "usage_not_included", "req_l"),
                (listing as ProbeResult.Failed).diagnostic,
            )
        }

    @Test
    fun `test and save keeps the catalog's view and masks names with every secret the run sent`() =
        runTest {
            // The listing is read with the first token; the trial gets the second, which a name holds.
            enqueueListing(
                catalog(
                    entry("gpt-a", "GPT A", LIST),
                    entry("gpt-b", "Echoes plan-token-two", LIST),
                    entry("gpt-hidden", "Hidden", JsonPrimitive("hide")),
                ),
            )
            server.enqueueSse(TRIAL_REPLY)
            val keys = Keys("plan-token-one", "plan-token-two")
            val passed =
                adapters(keys)
                    .probe()
                    .testAndSave(profile(), ModelId("gpt-b"), Kit.capabilities(), token = "pa-1")
                    as ProbeResult.Passed
            assertEquals(
                listOf(ListedModel(ModelId("gpt-a"), displayName = "GPT A"), ListedModel(ModelId("gpt-b"))),
                passed.models,
            )
            assertEquals(true, passed.candidateListed)
            server.next().assertBearer("plan-token-one")
            server.next().assertBearer("plan-token-two")
        }

    @Test
    fun `the plan catalog request carries no header the caller's map gains after the profile is made`() =
        runTest {
            val live = mutableMapOf<String, String>()
            val profile = Kit.profile(server.base(), ModelProtocol.OPENAI_RESPONSES, Kit.PLAN, headers = live)
            live[MARKER] = "added-later"
            enqueueListing(catalog(entry("gpt-a", "GPT A", LIST)))
            assertEquals(listOf("gpt-a"), adapters().probe().listModels(profile)?.map { it.id.value })
            val sent = server.next()
            assertEquals("/v1/models", sent.url.encodedPath)
            assertEquals(null, sent.headers[MARKER])
        }

    @Test
    fun `the trial's catalog request carries no header the caller's map gains after the profile is made`() =
        runTest {
            val live = mutableMapOf<String, String>()
            val profile = Kit.profile(server.base(), ModelProtocol.OPENAI_RESPONSES, Kit.PLAN, headers = live)
            live[MARKER] = "added-later"
            enqueueListing(catalog(entry("gpt-a", "GPT A", LIST)))
            server.enqueueSse(TRIAL_REPLY)
            adapters().probe().testAndSave(profile, ModelId("gpt-a"), Kit.capabilities(), token = "pa-1")
            val sent = server.next()
            assertEquals("/v1/models", sent.url.encodedPath)
            assertEquals(null, sent.headers[MARKER])
        }

    private companion object {
        const val MARKER = "X-Added-Later"

        val LIST = JsonPrimitive("list")

        /** A trial reply that passes with token `pa-1`. */
        const val TRIAL_REPLY =
            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[" +
                "{\"type\":\"function_call\",\"call_id\":\"c\",\"name\":\"confirm_connection\"," +
                "\"arguments\":\"{\\\"token\\\":\\\"pa-1\\\"}\"}]}}\n\n"
    }
}
