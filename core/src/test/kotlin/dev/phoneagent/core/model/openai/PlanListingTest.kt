package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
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
 * entries are meant for a picker, read with the plan's token and its error rules.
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
        )

    @Test
    fun `the plan catalog shows only models meant for a picker, in its order, by their names`() =
        runTest {
            enqueueListing(mixed)
            assertEquals(
                listOf(
                    ListedModel(ModelId("gpt-a"), displayName = "GPT A"),
                    ListedModel(ModelId("gpt-b")),
                    ListedModel(ModelId("gpt-c"), displayName = "GPT C"),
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
                listOf("gpt-a", "gpt-hidden", "gpt-b", "gpt-c", "gpt-null", "gpt-number"),
                models.map { it.id.value },
            )
            assertEquals(listOf("GPT A", "Hidden", null, "GPT C", "Null", "Number"), models.map { it.displayName })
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
            enqueueListing(catalog(*names.mapIndexed { i, (name, _) -> entry("m$i", name) }.toTypedArray()))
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
    fun `a 401 gets one fresh token, a second one means signing in again`() =
        runTest {
            server.enqueueError(401, """{"error":{"message":"token expired"}}""")
            enqueueListing(catalog(entry("gpt-a", visibility = LIST)))
            val keys = Keys("plan-token-old", "plan-token-new")
            assertEquals(listOf(ListedModel(ModelId("gpt-a"))), adapters(keys).probe().listModels(profile()))
            assertEquals(listOf(Kit.PLAN to null, Kit.PLAN to SecretValue("plan-token-old")), keys.asked)
            server.next().assertBearer("plan-token-old")
            server.next().assertBearer("plan-token-new")

            server.enqueueError(401, "{}")
            server.enqueueError(401, "{}")
            assertThrows<ModelError.SignInExpired> { adapters(Keys("a", "b")).probe().listModels(profile()) }
            assertEquals(4, server.requestCount)
        }

    @Test
    fun `after a refresh the listing masks the rejected token and the new one`() =
        runTest {
            server.enqueueError(401, "{}")
            enqueueListing(
                catalog(
                    entry("gpt-a", "Holds plan-token-new"),
                    entry("plan-token-new"),
                    entry("plan-token-old"),
                    entry("gpt-b", "Holds plan-token-old"),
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
    fun `plan listing failures map as plan errors, with the request id`() =
        runTest {
            server.enqueueError(403, """{"detail":"Not in this region."}""", "x-request-id" to "req_list_1")
            val error = assertThrows<ModelError.PlanNotEligible> { adapters().probe().listModels(profile()) }
            assertTrue(error.message!!.endsWith("Not in this region. (request id req_list_1)"), error.message)
            server.enqueueError(403, """{"detail":"Not in this region."}""", "x-request-id" to "req_list_2")
            val keyed = assertThrows<ModelError.Auth> { adapters().probe().listModels(profile(Kit.KEY)) }
            assertTrue("request id" !in keyed.message!!)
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
            server.enqueueSse(
                "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[" +
                    "{\"type\":\"function_call\",\"call_id\":\"c\",\"name\":\"confirm_connection\"," +
                    "\"arguments\":\"{\\\"token\\\":\\\"pa-1\\\"}\"}]}}\n\n",
            )
            val keys = Keys("plan-token-one", "plan-token-two")
            val passed =
                adapters(keys)
                    .probe()
                    .testAndSave(profile(), ModelId("gpt-hidden"), Kit.capabilities(), token = "pa-1")
                    as ProbeResult.Passed
            assertEquals(
                listOf(ListedModel(ModelId("gpt-a"), displayName = "GPT A"), ListedModel(ModelId("gpt-b"))),
                passed.models,
            )
            assertEquals(true, passed.candidateListed, "a hidden entry is still listed")
            server.next().assertBearer("plan-token-one")
            server.next().assertBearer("plan-token-two")
        }

    private companion object {
        val LIST = JsonPrimitive("list")
    }
}
