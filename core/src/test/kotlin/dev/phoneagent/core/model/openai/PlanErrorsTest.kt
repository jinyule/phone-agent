package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.ErrorDiagnostic.BodyShape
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * ChatGPT plan errors as OpenAI documents them (Sign in with ChatGPT, "Errors and recovery",
 * checked 2026-11-21): every structured code, the `{"detail": …}` admission bodies, the status
 * alone when no code is known, and the diagnostic kept with them. Tables collect every mismatch
 * before failing.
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
    ): ModelError {
        val failure = HttpFailure(status, headers, body)
        return if (plan) {
            PlanErrors.fromHttp(failure, Kit.NOW_MS, redactor).error
        } else {
            ProviderErrors.fromHttp(failure, Kit.NOW_MS, redactor)
        }
    }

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
    fun `admission bodies without an error object classify by status and quote none of their words`() {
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
            // The body's words are diagnostic text: no plan error quotes them.
            if ("admission said no" in error.message.orEmpty()) mismatches += "$status: the detail is kept"
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `plan errors carry a diagnostic, other errors do not, and no message holds the request id`() {
        val limit = body("You have reached your usage limit.", "subscription_sharing_usage_limit_exceeded")
        val id = headersOf("x-request-id", "req_abc123")
        val plan = http(429, limit, id)
        assertEquals(ModelErrorKind.QUOTA_EXCEEDED, plan.kind)
        assertEquals("quota exceeded: ${PlanErrors.WORDS_LEFT_OUT}", plan.message)
        assertEquals(
            ErrorDiagnostic(429, BodyShape.ERROR_OBJECT, "subscription_sharing_usage_limit_exceeded", "req_abc123"),
            plan.diagnostic,
        )
        val keyed = http(429, limit, id, plan = false)
        assertEquals(null, keyed.diagnostic)
        assertEquals("quota exceeded: You have reached your usage limit.", keyed.message)
        assertEquals(
            ErrorDiagnostic(429, BodyShape.ERROR_OBJECT, "subscription_sharing_usage_limit_exceeded"),
            http(429, limit).diagnostic,
        )
        val cut = http(400, body("x".repeat(600)), plan = false) as ModelError.InvalidRequest
        assertEquals("x".repeat(500), cut.detail)
    }

    @Test
    fun `a plan diagnostic tells the body's shapes apart`() {
        val mismatches = mutableListOf<String>()
        val shapes =
            listOf(
                """{"error":{"message":"m"}}""" to BodyShape.ERROR_OBJECT,
                """{"error":{"message":"m"},"detail":"d"}""" to BodyShape.ERROR_OBJECT,
                """{"detail":"admission said no"}""" to BodyShape.DETAIL,
                """{"detail":{"why":"no"}}""" to BodyShape.DETAIL,
                """{"error":"text"}""" to BodyShape.OTHER,
                """{"message":"m","code":"x"}""" to BodyShape.OTHER,
                """[{"error":{"message":"m"}}]""" to BodyShape.OTHER,
                "<html>Bad gateway</html>" to BodyShape.OTHER,
                // A bare word kotlinx reads as a literal: the body is text, whatever object holds it.
                "Unauthorized" to BodyShape.OTHER,
                """{"detail":plain_word}""" to BodyShape.OTHER,
                """{"error":{"type":"x","code":"c1","note":plain_word}}""" to BodyShape.OTHER,
                "" to BodyShape.EMPTY,
                "  \n " to BodyShape.EMPTY,
            )
        for ((text, shape) in shapes) {
            val seen = http(502, text).diagnostic
            if (seen?.status != 502 || seen.body != shape) mismatches += "'$text': $seen, expected $shape"
            val parsed = ProviderError.parse(text, Redactor.SHAPES_ONLY).body
            if (parsed != shape) mismatches += "'$text' parsed: $parsed, expected $shape"
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `a code that is not an identifier, or that a secret would mask, stays out of the diagnostic`() {
        assertEquals(null, http(400, body("m", "has space")).diagnostic?.code)
        assertEquals(null, http(400, body("m", "c".repeat(129))).diagnostic?.code)
        assertEquals("c".repeat(128), http(400, body("m", "c".repeat(128))).diagnostic?.code)
        val secret = Redactor(listOf("plan-token-code"))
        assertEquals(null, http(400, body("m", "plan-token-code"), redactor = secret).diagnostic?.code)
        assertEquals(
            null,
            http(400, body("m"), headersOf("x-request-id", "plan-token-code"), redactor = secret).diagnostic?.requestId,
        )
        // A numeric code is an identifier too.
        assertEquals("1113", http(400, """{"error":{"code":1113}}""").diagnostic?.code)
    }

    @Test
    fun `without a code it knows, a plan error classifies by status alone, never by its words`() {
        val mismatches = mutableListOf<String>()
        val words = "maximum context length; insufficient balance; does not support tools; model not found"
        val expected =
            listOf(
                400 to "INVALID_REQUEST param=input",
                401 to "AUTH param=null",
                402 to "QUOTA_EXCEEDED param=null",
                403 to "PLAN_NOT_ELIGIBLE param=null",
                404 to "INVALID_REQUEST param=model",
                405 to "INVALID_REQUEST param=input",
                408 to "NETWORK param=null",
                409 to "SERVER param=null",
                413 to "CONTEXT_OVERFLOW param=null",
                422 to "INVALID_REQUEST param=input",
                429 to "RATE_LIMITED param=null",
                500 to "SERVER param=null",
                502 to "SERVER param=null",
                503 to "OVERLOADED param=null",
                529 to "OVERLOADED param=null",
            )
        for ((status, shown) in expected) {
            val error = http(status, body(words, code = "not_a_known_code", param = "input"))
            val seen = "${error.kind} param=${(error as? ModelError.InvalidRequest)?.param}"
            if (seen != shown) mismatches += "$status: $seen, expected $shown"
        }
        assertEquals(emptyList<String>(), mismatches)
        // The same words decide for an API key.
        assertEquals(ModelErrorKind.QUOTA_EXCEEDED, http(429, body(words), plan = false).kind)
    }

    @Test
    fun `a plan's wait comes from its headers only`() {
        val words = body("Rate limit reached. Please try again in 7s.")
        assertEquals(null, http(429, words).retryAfterMs)
        assertEquals(2000L, http(429, words, headersOf("retry-after", "2")).retryAfterMs)
        assertEquals(1500L, http(503, words, headersOf("retry-after-ms", "1500")).retryAfterMs)
        assertEquals(7000L, http(429, words, plan = false).retryAfterMs)
    }

    @Test
    fun `a plan stream error reads no words and has no status`() {
        fun stream(
            message: String,
            code: String?,
            plan: Boolean = true,
        ) = ProviderErrors.fromStream(ProviderError(message, code, null, null), plan, requestId = "req_s")
        val overflow = stream("maximum context length exceeded", null)
        assertEquals(ModelErrorKind.SERVER, overflow.kind)
        assertEquals(ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, requestId = "req_s"), overflow.diagnostic)
        assertEquals(
            ModelErrorKind.CONTEXT_OVERFLOW,
            stream("maximum context length exceeded", null, plan = false).kind,
        )
        assertEquals(null, stream("maximum context length exceeded", null, plan = false).diagnostic)

        val limited = stream("Please try again in 7s.", "rate_limit_exceeded")
        assertEquals(null, limited.retryAfterMs)
        assertEquals(7000L, stream("Please try again in 7s.", "rate_limit_exceeded", plan = false).retryAfterMs)

        // A numeric code stands in for a status in the mapping, not in the diagnostic.
        val numeric = stream("insufficient balance", "429")
        assertEquals(ModelErrorKind.RATE_LIMITED, numeric.kind)
        assertEquals(ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, "429", "req_s"), numeric.diagnostic)
    }

    @Test
    fun `only a 401 that classifies as a refused token is worth a fresh one`() {
        val mismatches = mutableListOf<String>()
        val cases =
            listOf(
                Triple(401, "{}", true),
                Triple(401, """{"detail":"not accepted"}""", true),
                Triple(401, body("m", "token_expired"), true),
                Triple(401, body("m", "invalid_api_key"), true),
                Triple(401, body("m", "subscription_sharing_invalid_user"), true),
                Triple(401, body("m", "chatpass_v2_scope_not_authorized"), false),
                Triple(401, body("m", "CHATPASS_V2_INVALID_AUTHORIZATION_CONTEXT"), false),
                Triple(401, body("m", "usage_not_included"), false),
                Triple(401, body("m", "rate_limit_exceeded"), false),
                Triple(403, "{}", false),
                Triple(403, body("m", "invalid_api_key"), false),
            )
        for ((status, text, renews) in cases) {
            val failure = HttpFailure(status, headersOf(), text)
            val seen = PlanErrors.fromHttp(failure, Kit.NOW_MS, Redactor.SHAPES_ONLY).renewsToken
            if (seen != renews) mismatches += "$status $text: $seen"
        }
        assertEquals(emptyList<String>(), mismatches)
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
    fun `a plan request's errors carry its diagnostic, on the reply and inside the stream`() =
        runTest {
            server.enqueueError(403, """{"detail":"Not in this region."}""", "x-request-id" to "req_http_1")
            val refused = assertThrows<ModelError.PlanNotEligible> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals("plan not eligible: ${PlanErrors.WORDS_LEFT_OUT}", refused.message)
            assertEquals(ErrorDiagnostic(403, BodyShape.DETAIL, requestId = "req_http_1"), refused.diagnostic)

            val failed = Kit.wire("openai-responses/failed-plan-limit.sse")
            enqueueStream(failed)
            val limit = assertThrows<ModelError.QuotaExceeded> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals("quota exceeded: ${PlanErrors.WORDS_LEFT_OUT}", limit.message)
            assertEquals(
                ErrorDiagnostic(
                    null,
                    BodyShape.ERROR_OBJECT,
                    "subscription_sharing_usage_limit_exceeded",
                    "req_stream_1",
                ),
                limit.diagnostic,
            )

            // A failed response without an error object, and an error event.
            enqueueStream(
                "data: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\"}}\n\n",
            )
            val bare = assertThrows<ModelError> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals(ErrorDiagnostic(null, BodyShape.OTHER, requestId = "req_stream_1"), bare.diagnostic)
            enqueueStream("data: {\"type\":\"error\",\"code\":\"server_is_overloaded\",\"message\":\"busy\"}\n\n")
            val event = assertThrows<ModelError.Overloaded> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals(
                ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, "server_is_overloaded", "req_stream_1"),
                event.diagnostic,
            )

            enqueueStream(failed)
            val keyed = assertThrows<ModelError.QuotaExceeded> { model(Kit.KEY).send(Kit.request()) }
            assertEquals(null, keyed.diagnostic, "API-key requests keep their errors as they were")
            assertEquals("quota exceeded: You have reached your usage limit.", keyed.message)
        }

    /** A reply whose status line says [status], which HTTP does not define; OkHttp reads any three digits. */
    private fun enqueueOddStatus(status: Int) {
        server.enqueue(
            MockResponse
                .Builder()
                .status("HTTP/1.1 $status Odd")
                .body("{}")
                .build(),
        )
    }

    private fun planProfile() =
        Kit.profile(server.base(), protocol = ModelProtocol.OPENAI_RESPONSES, credential = Kit.PLAN)

    @ParameterizedTest
    @ValueSource(ints = [600, 999])
    fun `a plan reply whose status HTTP does not define fails as a bad response`(status: Int) =
        runTest {
            enqueueOddStatus(status)
            val error = assertThrows<ModelError.BadResponse> { model(Kit.PLAN).send(Kit.request()) }
            assertEquals(ErrorDiagnostic(null, BodyShape.OTHER), error.diagnostic)
        }

    @ParameterizedTest
    @ValueSource(ints = [600, 999])
    fun `a plan catalog reply whose status HTTP does not define fails as a bad response`(status: Int) =
        runTest {
            enqueueOddStatus(status)
            val probe = Kit.adapters(planBase = server.base()).probe()
            val error = assertThrows<ModelError.BadResponse> { probe.listModels(planProfile()) }
            assertEquals(ErrorDiagnostic(null, BodyShape.OTHER), error.diagnostic)
        }

    @ParameterizedTest
    @ValueSource(ints = [600, 999])
    fun `test and save reports a plan reply whose status HTTP does not define as a bad response`(status: Int) =
        runTest {
            enqueueOddStatus(status)
            val probe = Kit.adapters(planBase = server.base()).probe()
            val result = probe.testAndSave(planProfile(), Kit.MODEL, Kit.capabilities()) as ProbeResult.Failed
            assertEquals(ProbeStep.LIST_MODELS to ModelErrorKind.BAD_RESPONSE, result.step to result.kind)
            assertEquals(ErrorDiagnostic(null, BodyShape.OTHER), result.diagnostic)
        }

    /** A reply with a status HTTP does not define ([enqueueOddStatus]) whose error object has [code]. */
    private fun enqueueOddCode(
        status: Int,
        code: String,
    ) {
        server.enqueue(
            MockResponse
                .Builder()
                .status("HTTP/1.1 $status Odd")
                .addHeader("x-request-id", "req_odd")
                .body(body("m", code))
                .build(),
        )
    }

    @Test
    fun `a status HTTP does not define is a bad response for a plan even with a code it knows`() {
        val code = "subscription_sharing_usage_limit_exceeded"
        val failure = HttpFailure(600, headersOf("x-request-id", "req_odd"), body("m", code))
        val error = PlanErrors.fromHttp(failure, Kit.NOW_MS, Redactor.SHAPES_ONLY).error
        assertEquals(ModelErrorKind.BAD_RESPONSE, error.kind)
        assertEquals(
            ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, code, "req_odd"),
            error.diagnostic,
        )
    }

    @ParameterizedTest
    @CsvSource(
        "600, subscription_sharing_usage_limit_exceeded",
        "999, invalid_api_key",
        "600, usage_not_included",
        "600, context_length_exceeded",
        "600, rate_limit_exceeded",
    )
    fun `a plan reply whose status HTTP does not define fails as a bad response whatever its code`(
        status: Int,
        code: String,
    ) = runTest {
        enqueueOddCode(status, code)
        val error = assertThrows<ModelError.BadResponse> { model(Kit.PLAN).send(Kit.request()) }
        assertEquals(ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, code, "req_odd"), error.diagnostic)
        assertEquals(1, server.requestCount)
    }

    @ParameterizedTest
    @CsvSource("600, subscription_sharing_usage_limit_exceeded", "999, invalid_api_key", "600, usage_not_included")
    fun `a plan catalog reply whose status HTTP does not define fails as a bad response whatever its code`(
        status: Int,
        code: String,
    ) = runTest {
        enqueueOddCode(status, code)
        val probe = Kit.adapters(planBase = server.base()).probe()
        val error = assertThrows<ModelError.BadResponse> { probe.listModels(planProfile()) }
        assertEquals(ErrorDiagnostic(null, BodyShape.ERROR_OBJECT, code, "req_odd"), error.diagnostic)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an API key reply whose status HTTP does not define still maps by its code`() =
        runTest {
            enqueueOddCode(600, "insufficient_quota")
            val error = assertThrows<ModelError.QuotaExceeded> { model(Kit.KEY).send(Kit.request()) }
            assertEquals(null, error.diagnostic)
        }
}
