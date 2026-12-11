package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ReasoningKind
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.openai.Kit.assertBearer
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.json
import dev.phoneagent.core.model.openai.Kit.next
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ResponsesModelTest {
    private fun event(json: String) = "data: $json\n\n"

    @StartStop
    private val server = Kit.server()

    private val completed =
        "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"Hi\"}\n\n" +
            "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r\",\"status\":\"completed\",\"output\":" +
            "[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hi\"}]}]}}\n\n"

    private fun model(
        credential: Credential = Kit.KEY,
        keys: Keys = Keys(),
    ): ChatModel {
        val profile = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = credential)
        return Kit
            .adapters(
                keys,
                planBase = server.base(),
            ).unprobed(profile, Kit.MODEL, Kit.capabilities(), Kit.blobs())
    }

    @Test
    fun `posts a stateless streamed request`() =
        runTest {
            server.enqueueSse(completed)
            val reply = model().send(Kit.request(maxOutputTokens = 100))
            assertEquals(listOf(Part.Text("Hi")), reply.parts)
            val sent = server.next()
            assertEquals("/v1/responses", sent.url.encodedPath)
            sent.assertBearer(Kit.FAKE_KEY)
            val body = sent.json()
            assertEquals(JsonPrimitive(false), body["store"])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))), body["include"])
            assertEquals(JsonPrimitive(100), body["max_output_tokens"])
            assertFalse("previous_response_id" in body)
        }

    @Test
    fun `plan sign-in refreshes the token once on 401`() =
        runTest {
            server.enqueueError(401, """{"error":{"message":"token expired"}}""")
            server.enqueueSse(completed)
            val keys = Keys("plan-token-old", "plan-token-new")
            model(Kit.PLAN, keys).send(Kit.request(maxOutputTokens = 100))
            assertEquals(listOf(Kit.PLAN to null, Kit.PLAN to SecretValue("plan-token-old")), keys.asked)
            server.next().assertBearer("plan-token-old")
            val retried = server.next()
            retried.assertBearer("plan-token-new")
            assertFalse("max_output_tokens" in retried.json(), "plan requests drop fields the channel refuses")
        }

    @Test
    fun `a second 401 in plan mode is reported as it classifies, with its diagnostic`() =
        runTest {
            server.enqueueError(401, "{}")
            server.enqueueError(
                401,
                """{"error":{"message":"no","code":"subscription_sharing_invalid_user"}}""",
                "x-request-id" to "req_second",
            )
            val keys = Keys("plan-token-one", "plan-token-two")
            val error = assertThrows<ModelError.Auth> { model(Kit.PLAN, keys).send(Kit.request()) }
            assertEquals(
                ErrorDiagnostic(401, BodyShape.ERROR_OBJECT, "subscription_sharing_invalid_user", "req_second"),
                error.diagnostic,
            )
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `a plan 401 that a fresh token cannot fix is not refreshed`() =
        runTest {
            val unfixable =
                listOf(
                    "chatpass_v2_scope_not_authorized" to ModelErrorKind.AUTH,
                    "chatpass_v2_invalid_authorization_context" to ModelErrorKind.AUTH,
                    "usage_not_included" to ModelErrorKind.PLAN_NOT_ELIGIBLE,
                    "subscription_sharing_usage_limit_exceeded" to ModelErrorKind.QUOTA_EXCEEDED,
                )
            for ((code, kind) in unfixable) {
                server.enqueueError(401, """{"error":{"message":"no","code":"$code"}}""")
                val keys = Keys("plan-token-one", "plan-token-two")
                val error = assertThrows<ModelError> { model(Kit.PLAN, keys).send(Kit.request()) }
                assertEquals(kind, error.kind, code)
                assertEquals(code, error.diagnostic?.code, code)
                assertEquals(listOf(Kit.PLAN to null), keys.asked, code)
            }
            assertEquals(unfixable.size, server.requestCount)
        }

    @Test
    fun `api keys are never refreshed`() =
        runTest {
            server.enqueueError(401, """{"error":{"message":"Incorrect API key","code":"invalid_api_key"}}""")
            val keys = Keys()
            assertThrows<ModelError.Auth> { model(keys = keys).send(Kit.request()) }
            assertEquals(1, keys.asked.size)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `plan 403 is not eligible`() =
        runTest {
            server.enqueueError(403, """{"detail":"Your plan does not include this."}""")
            assertThrows<ModelError.PlanNotEligible> { model(Kit.PLAN).send(Kit.request()) }
        }

    @Test
    fun `other failures go to the caller at once`() =
        runTest {
            server.enqueueError(400, """{"error":{"message":"input[0]: bad","param":"input"}}""")
            assertEquals("input", assertThrows<ModelError.InvalidRequest> { model().send(Kit.request()) }.param)
            server.enqueueError(500, """{"error":{"message":"include broke"}}""")
            assertThrows<ModelError.Server> { model().send(Kit.request()) }
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `the saved options decide about include`() =
        runTest {
            server.enqueueSse(completed)
            val profile = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES)
            val wire = WireOptions(responses = ResponsesQuirks(includeEncryptedReasoning = false))
            Kit.adapters().model(profile, Kit.MODEL, Kit.capabilities(), Kit.blobs(), wire).send(Kit.request())
            assertFalse("include" in server.next().json())
        }

    @Test
    fun `encrypted reasoning comes back verbatim and is replayed`() =
        runTest {
            val item =
                """{"id":"rs_9","type":"reasoning","summary":[],"encrypted_content":"gAAAA-test",""" +
                    """"content":[{"type":"reasoning_text","text":"raw"}]}"""
            server.enqueueSse(
                event("""{"type":"response.output_item.done","item":$item}""") +
                    event(
                        """{"type":"response.reasoning_text.delta","item_id":"rs_9","content_index":0,"delta":"raw"}""",
                    ) +
                    event("""{"type":"response.completed","response":{"status":"completed"}}"""),
            )
            server.enqueueSse(completed)
            val model = model()
            val deltas = Deltas()
            val reply = model.send(Kit.request(), deltas)
            val reasoning = reply.parts.single() as Part.Reasoning
            assertEquals(ReasoningKind.RESPONSES_ENCRYPTED, reasoning.kind)
            assertEquals("raw", reasoning.summary)
            assertEquals("raw", deltas.reasoning)
            assertEquals(StopReason.END_TURN, reply.stopReason)
            server.next()
            val history =
                Kit.request(
                    Kit.user("Hi"),
                    dev.phoneagent.core.model
                        .Message(dev.phoneagent.core.model.Role.ASSISTANT, reply.parts),
                )
            model.send(history)
            val input = server.next().json()["input"] as JsonArray
            assertEquals(
                kotlinx.serialization.json.Json
                    .parseToJsonElement(item),
                input[1],
            )
        }

    @Test
    fun `stream failures and odd events`() =
        runTest {
            server.enqueueSse(
                event(
                    """{"type":"response.failed","response":""" +
                        """{"error":{"code":"server_is_overloaded","message":"busy"}}}""",
                ),
            )
            assertThrows<ModelError.Overloaded> { model().send(Kit.request()) }
            server.enqueueSse(event("""{"type":"error","error":{"code":"insufficient_quota","message":"pay"}}"""))
            assertThrows<ModelError.QuotaExceeded> { model().send(Kit.request()) }
            server.enqueueSse(event("""not json"""))
            assertThrows<ModelError.BadResponse> { model().send(Kit.request()) }
            server.enqueueSse(event("""[1]"""))
            assertThrows<ModelError.BadResponse> { model().send(Kit.request()) }
            server.enqueueSse(
                event("""{"type":"response.output_item.done","item":{"type":"function_call","name":"x"}}""") +
                    event("""{"type":"response.completed","response":{"status":"completed"}}"""),
            )
            assertThrows<ModelError.BadResponse> { model().send(Kit.request()) }
            server.enqueueSse(
                event(
                    """{"type":"response.output_item.done","item":{"type":"function_call","name":"x","call_id":" "}}""",
                ) +
                    event("""{"type":"response.completed","response":{"status":"completed"}}"""),
            )
            assertThrows<ModelError.BadResponse> { model().send(Kit.request()) }
            server.enqueue(
                mockwebserver3.MockResponse
                    .Builder()
                    .body("{\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"later\"}}")
                    .build(),
            )
            assertThrows<ModelError.RateLimited> { model().send(Kit.request()) }
            server.enqueueSse(
                event(
                    """{"type":"response.output_item.added",""" +
                        """"item":{"type":"function_call","name":"x","call_id":" "}}""",
                ),
            )
            assertThrows<ModelError.BadResponse> { model().send(Kit.request()) }
        }

    @Test
    fun `events by name, done markers, hosted items and incomplete replies`() =
        runTest {
            server.enqueueSse(
                "event: response.output_text.delta\ndata: {\"delta\":\"A\"}\n\n" +
                    event("""{"type":"response.output_item.added","item":{"type":"message"}}""") +
                    event("""{"type":"response.function_call_arguments.delta","item_id":"unknown","delta":"{}"}""") +
                    event("""{"type":"response.output_item.done","item":{"type":"web_search_call"}}""") +
                    event("""{"type":"response.output_item.done","item":{"type":"message","content":[]}}""") +
                    event("""[DONE]""") +
                    "event: response.incomplete\ndata: {\"response\":{\"status\":\"incomplete\"}}\n\n",
            )
            val deltas = Deltas()
            val reply = model().send(Kit.request(), deltas)
            assertEquals(emptyList<Part>(), reply.parts)
            assertEquals(StopReason.OTHER, reply.stopReason)
            assertEquals("A", deltas.text)
            server.enqueueSse(event("""{"type":"response.completed","response":{"status":"completed"}}"""))
            assertEquals(StopReason.END_TURN, model().send(Kit.request()).stopReason)
        }
}
