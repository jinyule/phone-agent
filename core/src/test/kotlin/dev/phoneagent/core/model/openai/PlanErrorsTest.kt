package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueError
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit5.StartStop
import okhttp3.Headers
import okhttp3.Headers.Companion.headersOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * ChatGPT plan errors as OpenAI documents them (Sign in with ChatGPT, "Errors and recovery",
 * checked 2026-11-21): every structured code, the `{"detail": …}` admission bodies, and the
 * request id kept with them. Tables collect every mismatch before failing.
 */
class PlanErrorsTest {
    @StartStop
    private val server = Kit.server()

    /** A documented code: its status, the kind it must become, whether a plain retry may help, and its param. */
    private class Row(
        val code: String,
        val status: Int,
        val kind: ModelErrorKind,
        val retry: Boolean,
        val param: String? = null,
    )

    private val documented =
        listOf(
            // Explain the restriction; do not repeat the request or loop through OAuth.
            Row("subscription_sharing_user_not_eligible", 403, ModelErrorKind.PLAN_NOT_ELIGIBLE, retry = false),
            // Pause plan requests and point to usage settings; it may be the app's own limit.
            Row("subscription_sharing_usage_limit_exceeded", 429, ModelErrorKind.QUOTA_EXCEEDED, retry = false),
            // Keep the credentials and retry later with bounded backoff.
            Row("subscription_sharing_usage_unavailable", 503, ModelErrorKind.OVERLOADED, retry = true),
            // Remove what error.param names; do not retry the same body.
            Row(
                "subscription_sharing_unsupported_capability",
                400,
                ModelErrorKind.INVALID_REQUEST,
                retry = false,
                param = "tools",
            ),
            // Check the method and endpoint.
            Row("subscription_sharing_route_not_supported", 403, ModelErrorKind.INVALID_REQUEST, retry = false),
            // Diagnose the credential; ask for a new sign-in only after revocation or a terminal refresh error.
            Row("subscription_sharing_invalid_user", 401, ModelErrorKind.AUTH, retry = false),
            // Check the client and grant configuration rather than retrying or changing billing.
            Row("chatpass_v2_scope_not_authorized", 403, ModelErrorKind.AUTH, retry = false),
            Row("chatpass_v2_invalid_authorization_context", 403, ModelErrorKind.AUTH, retry = false),
            // Keep the credentials and retry with bounded backoff.
            Row("subscription_sharing_user_unavailable", 503, ModelErrorKind.OVERLOADED, retry = true),
        )

    private fun body(
        message: String,
        code: String? = null,
        param: String? = null,
    ): String {
        val fields = listOfNotNull(code?.let { "\"code\":\"$it\"" }, param?.let { "\"param\":\"$it\"" })
        return "{\"error\":{\"message\":\"$message\"${fields.joinToString("") { ",$it" }}}}"
    }

    private fun http(
        status: Int,
        body: String,
        headers: Headers = headersOf(),
        plan: Boolean = true,
        redactor: Redactor = Redactor.SHAPES_ONLY,
    ): ModelError = ProviderErrors.fromHttp(HttpFailure(status, headers, body), plan, Kit.NOW_MS, redactor)

    /** What the table compares: the kind, whether a plain retry may help, and the param of a refused request. */
    private fun ModelError.shown(): String =
        "$kind retry=${kind.retryable} param=${(this as? ModelError.InvalidRequest)?.param}"

    @Test
    fun `every documented code maps by its code, in a reply and in a stream`() {
        val mismatches = mutableListOf<String>()
        for (row in documented) {
            val expected =
                "${row.kind} retry=${row.retry} param=" +
                    (row.param ?: "request".takeIf { row.kind == ModelErrorKind.INVALID_REQUEST })
            // A stream's error carries no status: only the code can decide there.
            val seen =
                listOf(
                    "HTTP ${row.status}" to http(row.status, body("m", row.code, row.param)),
                    "stream" to ProviderErrors.fromStream(ProviderError("m", row.code, null, row.param), plan = true),
                )
            for ((where, error) in seen) {
                if (error.shown() !=
                    expected
                ) {
                    mismatches += "${row.code} ($where): ${error.shown()}, expected $expected"
                }
            }
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `admission bodies without an error object classify by status and keep their words`() {
        val mismatches = mutableListOf<String>()
        val expected =
            listOf(
                // The signed identity or direct permission was not accepted.
                401 to "AUTH retry=false",
                // A policy or permission check, such as the serving region.
                403 to "PLAN_NOT_ELIGIBLE retry=false",
                // Direct routing unavailable: keep the credentials, back off.
                503 to "OVERLOADED retry=true",
            )
        for ((status, shown) in expected) {
            val error = http(status, """{"detail":"admission said no ($status)"}""")
            val seen = "${error.kind} retry=${error.kind.retryable}"
            if (seen != shown) mismatches += "$status: $seen, expected $shown"
            // Overloaded carries no detail; the others quote the body's words.
            if (status != 503 && "admission said no ($status)" !in error.message.orEmpty()) {
                mismatches += "$status: the detail is not kept"
            }
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `plan errors carry the reply's request id, other errors do not`() {
        val limit = body("You have reached your usage limit.", "subscription_sharing_usage_limit_exceeded")
        val id = headersOf("x-request-id", "req_abc123")
        val plan = http(429, limit, id)
        assertEquals(ModelErrorKind.QUOTA_EXCEEDED, plan.kind)
        assertTrue(
            plan.message!!.endsWith(": You have reached your usage limit. (request id req_abc123)"),
            plan.message,
        )
        assertFalse("request id" in http(429, limit, id, plan = false).message!!)
        assertFalse("request id" in http(429, limit).message!!, "no header, no id")
    }

    @Test
    fun `the id follows the provider's words when those are cut`() {
        val error = http(400, body("x".repeat(600)), headersOf("x-request-id", "r1")) as ModelError.InvalidRequest
        assertEquals("x".repeat(500) + " (request id r1)", error.detail)
    }

    @Test
    fun `only identifier-shaped request ids are kept`() {
        fun kept(
            value: String,
            redactor: Redactor = Redactor.SHAPES_ONLY,
        ): String? {
            val headers = Headers.Builder().addUnsafeNonAscii("x-request-id", value).build()
            return RequestId.of(headers, redactor)
        }
        val mismatches = mutableListOf<String>()

        fun check(
            value: String,
            expected: String?,
            redactor: Redactor = Redactor.SHAPES_ONLY,
        ) {
            val seen = kept(value, redactor)
            if (seen != expected) mismatches += "'${value.take(20)}' (${value.length}): $seen, expected $expected"
        }
        check("req-1.a:b_C", "req-1.a:b_C")
        check("  req_1 ", "req_1")
        check("a".repeat(128), "a".repeat(128))
        check("a".repeat(129), null)
        check("", null)
        check("req 1", null)
        check("req/1", null)
        check("req_é", null)
        check("req_secret_123", null, Redactor(listOf("req_secret_123")))
        check("req_secret_123", "req_secret_123")
        assertEquals(emptyList<String>(), mismatches)
        assertEquals(null, RequestId.of(headersOf(), Redactor.SHAPES_ONLY))
    }

    @Test
    fun `the mapping reads the provider's words, not the request id`() {
        val error = http(400, body("bad input"), headersOf("x-request-id", "req_context_length_9"))
        assertEquals(ModelErrorKind.INVALID_REQUEST, error.kind, "an id that reads like a context overflow")
    }

    private fun model(credential: Credential): ChatModel {
        val profile = Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = credential)
        return Kit.adapters(planBase = server.base()).unprobed(profile, Kit.MODEL, Kit.capabilities(), Kit.blobs())
    }

    private fun enqueueStream(body: String) {
        server.enqueue(
            MockResponse
                .Builder()
                .addHeader("Content-Type", "text/event-stream")
                .addHeader("x-request-id", "req_stream_1")
                .body(body)
                .build(),
        )
    }

    @Test
    fun `a plan request's errors carry its id, on the reply and inside the stream`() =
        runTest {
            server.enqueueError(403, """{"detail":"Not in this region."}""", "x-request-id" to "req_http_1")
            val refused = assertThrows<ModelError.PlanNotEligible> { model(Kit.PLAN).send(Kit.request()) }
            assertTrue(refused.message!!.endsWith("Not in this region. (request id req_http_1)"), refused.message)

            val failed = Kit.wire("openai-responses/failed-plan-limit.sse")
            enqueueStream(failed)
            val limit = assertThrows<ModelError.QuotaExceeded> { model(Kit.PLAN).send(Kit.request()) }
            assertTrue(limit.message!!.endsWith("(request id req_stream_1)"), limit.message)

            enqueueStream(failed)
            val keyed = assertThrows<ModelError.QuotaExceeded> { model(Kit.KEY).send(Kit.request()) }
            assertFalse("request id" in keyed.message!!, "API-key requests keep their errors as they were")
        }
}
