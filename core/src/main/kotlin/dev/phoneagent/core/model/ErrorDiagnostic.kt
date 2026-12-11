package dev.phoneagent.core.model

import kotlinx.serialization.Serializable

/**
 * What a ChatGPT plan failure leaves to report besides its kind (Sign in with ChatGPT, "Errors and
 * recovery": keep the actual HTTP status, the body's shape, the error code and the request id).
 * The same value goes to "test and save" results and to the session log. It holds identifiers
 * only, never the provider's words: [code] and [requestId] are 1 to 128 letters, digits and
 * `._:-`, and adapters keep them only when masking with every secret the request sent leaves them
 * as they are. Construction rejects any other value without echoing it.
 *
 * @property status the HTTP status of the reply; `null` for an error reported inside a stream that
 *   opened with 200 (a numeric code there is not a status), and for a reply whose status line holds
 *   a number HTTP does not define (outside 100..599: an HTTP client reads any three digits).
 * @property body what the body held.
 * @property code the error's `code`, or `null`.
 * @property requestId the reply's `x-request-id`, or `null`.
 */
@Serializable
public data class ErrorDiagnostic(
    val status: Int?,
    val body: BodyShape,
    val code: String? = null,
    val requestId: String? = null,
) {
    init {
        require(status == null || isHttpStatus(status)) { "error diagnostic: status $status is not an HTTP status" }
        require(code == null || isDiagnosticIdentifier(code)) { "error diagnostic: code is not an identifier" }
        require(requestId == null || isDiagnosticIdentifier(requestId)) {
            "error diagnostic: requestId is not an identifier"
        }
    }

    /** What an error body held. */
    @Serializable
    public enum class BodyShape {
        /** An error object: `{"error": {…}}`, or a stream's error event. */
        ERROR_OBJECT,

        /** `{"detail": …}` without an error object, as the plan route's admission answers. */
        DETAIL,

        /** Anything else: other JSON, or text that is not JSON. */
        OTHER,

        /** Nothing, or only whitespace. */
        EMPTY,
    }
}

/** Whether [value] may stand in an [ErrorDiagnostic] as a code or request id: 1 to 128 of `[A-Za-z0-9._:-]`. */
internal fun isDiagnosticIdentifier(value: String): Boolean = DIAGNOSTIC_IDENTIFIER.matches(value)

private val DIAGNOSTIC_IDENTIFIER = Regex("[A-Za-z0-9._:-]{1,128}")

/** Whether [status] is one HTTP defines (100..599) and so may stand in an [ErrorDiagnostic]. */
internal fun isHttpStatus(status: Int): Boolean = status in HTTP_STATUSES

private val HTTP_STATUSES = 100..599
