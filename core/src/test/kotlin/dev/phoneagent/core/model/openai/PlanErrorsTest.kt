package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import okhttp3.Headers
import okhttp3.Headers.Companion.headersOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * ChatGPT plan errors as OpenAI documents them (Sign in with ChatGPT, "Errors and recovery",
 * checked 2026-11-21): every structured code and the `{"detail": …}` admission bodies. Tables
 * collect every mismatch before failing.
 */
class PlanErrorsTest {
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
}
