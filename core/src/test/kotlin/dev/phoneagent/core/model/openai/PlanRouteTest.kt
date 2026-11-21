package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.openai.Kit.assertBearer
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.literalUrl
import dev.phoneagent.core.model.openai.Kit.next
import dev.phoneagent.core.model.openai.Kit.prepared
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Where a ChatGPT plan's token may go (plan-r2 §3.1, Codex plan review B1): the plan route only,
 * whatever base URL the profile names, and with no extra headers. Every refusal happens before the
 * token is fetched, so nothing is sent anywhere.
 */
class PlanRouteTest {
    /** The plan route of these tests. */
    @StartStop
    private val route = Kit.server()

    /** Somewhere else. */
    @StartStop
    private val other = Kit.server()

    private fun adapters(keys: Keys = Keys("plan-token")) = Kit.adapters(keys, planBase = route.base())

    private fun profile(
        base: String,
        credential: Credential = Kit.PLAN,
    ) = Kit.profile(base, protocol = ModelProtocol.OPENAI_RESPONSES, credential = credential)

    /** Base URLs that differ from the route in one part each. */
    private fun elsewhere(): Map<String, String> {
        val url = route.literalUrl("/v1")
        return mapOf(
            "another server" to other.base(),
            "another path" to route.literalUrl("/v2").toString().removeSuffix("/"),
            "another scheme" to
                url
                    .newBuilder()
                    .scheme("https")
                    .build()
                    .toString()
                    .removeSuffix("/"),
            "a longer path" to route.literalUrl("/v1/x").toString().removeSuffix("/"),
        )
    }

    private fun assertNothingSent(
        what: String,
        keys: Keys,
    ) {
        assertEquals(emptyList<Any>(), keys.asked, "$what: the token was fetched")
        assertEquals(0, route.requestCount, "$what: a request reached the route")
        assertEquals(0, other.requestCount, "$what: a request went elsewhere")
    }

    @Test
    fun `a plan profile naming another address is refused before its token is fetched`() =
        runTest {
            for ((what, base) in elsewhere()) {
                val listing = Keys("plan-token")
                val listed =
                    assertThrows<ModelError.InvalidRequest> { adapters(listing).probe().listModels(profile(base)) }
                assertEquals("baseUrl", listed.param, what)
                assertNothingSent("$what, listing", listing)

                val inference = Keys("plan-token")
                val model = adapters(inference).unprobed(profile(base), Kit.MODEL, Kit.capabilities(), Kit.blobs())
                assertEquals(
                    "baseUrl",
                    assertThrows<ModelError.InvalidRequest> { model.send(Kit.request()) }.param,
                    what,
                )
                assertNothingSent("$what, inference", inference)

                val trial = Keys("plan-token")
                val result = adapters(trial).probe().testAndSave(profile(base), Kit.MODEL, Kit.capabilities())
                val failed = result as ProbeResult.Failed
                assertEquals(ProbeStep.LIST_MODELS, failed.step, what)
                assertEquals(ModelErrorKind.INVALID_REQUEST, failed.kind, what)
                assertNothingSent("$what, test and save", trial)
            }
        }

    @Test
    fun `the refusal names the route and nothing of the profile`() =
        runTest {
            val error =
                assertThrows<ModelError.InvalidRequest> { adapters().probe().listModels(profile(other.base())) }
            assertEquals("ChatGPT plan sign-in only sends its token to ${route.base()}", error.detail)
        }

    @Test
    fun `a plan profile on the route reaches the route's two endpoints with its token`() =
        runTest {
            route.enqueue(MockResponse.Builder().body("""{"models":[]}""").build())
            assertEquals(emptyList<ListedModel>(), adapters().probe().listModels(profile(route.base())))
            val listing = route.next()
            assertEquals("GET", listing.method)
            assertEquals("/v1/models", listing.url.encodedPath)
            listing.assertBearer("plan-token")

            route.enqueueError(400, "{}")
            assertThrows<ModelError> {
                adapters()
                    .unprobed(
                        profile(route.base()),
                        Kit.MODEL,
                        Kit.capabilities(),
                        Kit.blobs(),
                    ).send(Kit.request())
            }
            val inference = route.next()
            assertEquals("POST", inference.method)
            assertEquals("/v1/responses", inference.url.encodedPath)
            inference.assertBearer("plan-token")
        }

    @Test
    fun `an API key goes wherever its profile says`() =
        runTest {
            other.enqueue(MockResponse.Builder().body("""{"data":[{"id":"m"}]}""").build())
            val keys = Keys("sk-test-not-a-real-key")
            val models = adapters(keys).probe().listModels(profile(other.base(), Kit.KEY))
            assertEquals(listOf(ListedModel(ModelId("m"))), models)
            other.next().assertBearer("sk-test-not-a-real-key")
        }

    @Test
    fun `a redirect from the route is not followed`() =
        runTest {
            val target = other.literalUrl("/v1/responses").toString()
            route.enqueue(
                MockResponse
                    .Builder()
                    .code(307)
                    .addHeader("Location", target)
                    .build(),
            )
            val model = adapters().unprobed(profile(route.base()), Kit.MODEL, Kit.capabilities(), Kit.blobs())
            assertThrows<ModelError.InvalidRequest> { model.send(Kit.request()) }
            assertEquals(1, route.requestCount)
            assertEquals(0, other.requestCount, "the token followed the redirect")
        }

    @Test
    fun `outside tests the route is OpenAI's API`() {
        val route = OpenAiAdapters(Keys()).env.planRoute
        assertEquals("https://api.openai.com/v1", route.base.toString())
        assertEquals("https://api.openai.com/v1/models", route.models.toString())
        assertEquals("https://api.openai.com/v1/responses", route.responses.toString())
        assertEquals(ProviderPresets.CHATGPT.baseUrl, route.base.toString())
    }

    @Test
    fun `a base URL is compared normalized, the default port and host case written either way`() {
        fun checked(base: String) =
            PRODUCTION_PLAN_ROUTE.checkedPlan(
                Kit.profile(base, protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN),
            )
        for (base in listOf(
            "https://api.openai.com/v1",
            "https://api.openai.com:443/v1",
            "https://API.OpenAI.com/v1",
        )) {
            assertTrue(checked(base), base)
        }
        val others =
            listOf(
                "https://api.openai.com:8443/v1",
                "https://api.openai.com/V1",
                "https://api.openai.com.example/v1",
                "https://api.openai.com/v1/responses",
            )
        for (base in others) {
            assertEquals("baseUrl", assertThrows<ModelError.InvalidRequest>(base) { checked(base) }.param, base)
        }
    }

    @Test
    fun `a plan profile carries no extra headers`() {
        val refused =
            assertThrows<IllegalArgumentException> {
                Kit.profile(
                    route.base(),
                    protocol = ModelProtocol.OPENAI_RESPONSES,
                    credential = Kit.PLAN,
                    headers = mapOf("Host" to "elsewhere.example"),
                )
            }
        assertTrue("no extra headers" in refused.message.orEmpty())
        // An API key's profile still may.
        Kit.profile(route.base(), protocol = ModelProtocol.OPENAI_RESPONSES, headers = mapOf("X-Team" to "phone"))
    }

    @Test
    fun `a plan request whose snapshot carries headers is refused before sending`() =
        runTest {
            val keys = Keys("plan-token")
            val model = adapters(keys).unprobed(profile(route.base()), Kit.MODEL, Kit.capabilities(), Kit.blobs())
            val prepared = model.prepared(Kit.request())
            val logged = prepared.copy(wire = prepared.wire.copy(headers = mapOf("X-Team" to "phone")))
            val error = assertThrows<ModelError.InvalidRequest> { model.complete(logged) {} }
            assertEquals("wire.headers", error.param)
            assertNothingSent("headers in the snapshot", keys)
        }
}
